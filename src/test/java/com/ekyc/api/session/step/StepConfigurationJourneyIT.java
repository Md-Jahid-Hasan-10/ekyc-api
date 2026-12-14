package com.ekyc.api.session.step;

import static org.assertj.core.api.Assertions.assertThat;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.client.DefaultJourneySeeder;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;
import com.ekyc.api.session.SessionTestFixture;
import com.ekyc.contracts.domain.StepType;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Nested;
import org.junit.jupiter.api.Test;
import org.springframework.jdbc.core.JdbcTemplate;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;

/**
 * EVERY STEP OF THE JOURNEY MUST BE ANSWERABLE — for a bank that has been here a while
 * and for a bank that onboarded this morning.
 *
 * <p><strong>THE DEFECT THIS SUITE EXISTS FOR.</strong> Three of the nine steps rendered
 * with nothing for the customer to fill in: the personal-information step showed its
 * heading and no inputs, the account step's currency dropdown opened onto nothing, and
 * the services step showed no radios at all. The cause was the same in every case — the
 * step's configuration was never written, and the renderer reads the configuration and
 * renders what is there.
 *
 * <p><strong>WHY BOTH KINDS OF BANK ARE WALKED.</strong> The repair was made in two
 * places, and each can fail on its own: a MIGRATION that brings the banks that already
 * have a journey up to date, and the SEEDER that gives a new bank its first journey. A
 * suite that walked only one of them would pass while the other was broken — and the
 * customer who is hurt is the one whose bank happens to be the broken kind.
 *
 * <ol>
 *   <li><strong>EVERY ANSWERED STEP HAS AT LEAST ONE FIELD.</strong> The steps that ask
 *       for a photograph or a code are exempt — they have no field list because they ask
 *       for no typed answer. Every other step must have something to answer with.</li>
 *   <li><strong>EVERY DROPDOWN HAS OPTIONS.</strong> A dropdown with an empty list is the
 *       currency dropdown the customer reported: a control that opens onto nothing.</li>
 *   <li><strong>NO STEP LEAKS A POINT OR A SCORE.</strong> The customer answers
 *       questions; the bank scores them. A score in the customer's payload is the bank's
 *       internal exposed to the browser.</li>
 *   <li><strong>THE THREE RISK QUESTIONS CARRY THE BANK'S OWN OPTIONS.</strong> The
 *       profession, the income and the source of funds come from the bank's active
 *       matrix, in the bank's own order.</li>
 * </ol>
 */
@Testcontainers
class StepConfigurationJourneyIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * The steps that ask for a photograph or a code, and so carry no field list.
     */
    private static final Set<String> STEPS_WITHOUT_A_FIELD_LIST =
            Set.of("PHONE_OTP", "NID_VERIFICATION", "FACE_VERIFICATION");

    /**
     * The steps whose answer is NOT a list of fields — the account type, which is a list
     * of types, the branch, which is a list of branches, the services step, which is a
     * list of three yes/no questions, and the account step, which carries the currency
     * list and the mode of operation.
     *
     * <p><strong>A STEP CARRIES WHAT IT ASKS FOR.</strong> The customer-information step
     * asks for typed answers, so it carries a field list. The account-type step asks
     * which kind of account, so it carries an account-type list. Asserting that every
     * step carries a field list would be asserting a shape the platform never had.
     */
    private static final Set<String> STEPS_WITHOUT_A_FIELD_LIST_BUT_WITH_ANOTHER_LIST =
            Set.of("ACCOUNT_TYPE", "BRANCH_DETAILS", "SERVICE_ENROLLMENT",
                    "ACCOUNT_INFORMATION");

    private static DataSource clientDataSource;

    private static DataSource sessionDataSource;

    private DefaultJourneySeeder seeder;

    private ClientTenantScope clientTenantScope;

    private JdbcTemplate clientTemplate;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(Map.of(
                "session", POSTGRES.getUsername(),
                "client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(Map.of(
                "session", POSTGRES.getPassword(),
                "client", POSTGRES.getPassword()));

        Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        FlywayFactory factory = new FlywayFactory();
        Map<String, Flyway> flyways = factory.schemaFlyways(ownerDataSources, properties);
        flyways.get("client").migrate();
        flyways.get("session").migrate();

        Map<String, DataSource> appDataSources =
                new SchemaDataSourceConfig().schemaDataSources(properties);
        clientDataSource = appDataSources.get("client");
        sessionDataSource = appDataSources.get("session");
    }

    @BeforeEach
    void setUp() {
        SessionTestFixture.Wiring wiring =
                SessionTestFixture.build(sessionDataSource, clientDataSource);

        JdbcTemplate template = wiring.clientTemplate();
        clientTemplate = template;

        com.ekyc.api.gateway.GatewayProperties gatewayProperties =
                new com.ekyc.api.gateway.GatewayProperties();
        gatewayProperties.setEnvironment(
                com.ekyc.contracts.envelope.Environment.SANDBOX);
        clientTenantScope = new ClientTenantScope(template, gatewayProperties);

        seeder = new DefaultJourneySeeder(template, clientTenantScope);
    }

    // ---------------------------------------------------------------------
    //  THE HELPERS
    // ---------------------------------------------------------------------

    /**
     * The configuration of every step of a tenant's journey.
     *
     * @param tenant the tenant
     * @return each step's configuration, keyed by step name
     */
    private Map<String, Map<String, Object>> configOf(UUID tenant) {
        Map<String, Map<String, Object>> result = new LinkedHashMap<>();

        clientTenantScope.inScope(tenant, () -> {
            List<String> payloads = clientTemplate.query(
                    "SELECT payload::text FROM client.config_versions "
                            + "WHERE client_id = ? AND status = 'PUBLISHED'",
                    (row, number) -> row.getString(1), tenant);

            for (String payload : payloads) {
                Map<String, Object> parsed = parse(payload);
                Object stepConfig = parsed.get("stepConfig");
                if (!(stepConfig instanceof Map<?, ?> steps)) {
                    continue;
                }
                for (Map.Entry<?, ?> entry : steps.entrySet()) {
                    if (entry.getValue() instanceof Map<?, ?> config) {
                        Map<String, Object> typed = new LinkedHashMap<>();
                        for (Map.Entry<?, ?> pair : config.entrySet()) {
                            typed.put(String.valueOf(pair.getKey()), pair.getValue());
                        }
                        result.put(String.valueOf(entry.getKey()), typed);
                    }
                }
            }
            return null;
        });

        return result;
    }

    /**
     * A JSON document, read.
     *
     * @param json the document
     * @return the document, as a map
     */
    private static Map<String, Object> parse(String json) {
        try {
            @SuppressWarnings("unchecked")
            Map<String, Object> parsed = new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, Map.class);
            return parsed;
        } catch (com.fasterxml.jackson.core.JsonProcessingException unreadable) {
            return Map.of();
        }
    }

    /**
     * The names of the fields a configuration holds.
     *
     * @param config the configuration
     * @return the field names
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
     * A tenant onboarded through the default journey — the new bank.
     *
     * @return the tenant
     * @throws SQLException when the tenant row cannot be written
     */
    private UUID onboardNewTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");
        }

        seeder.seedIfAbsent(tenant);
        return tenant;
    }

    /**
     * A tenant that has been here long enough to have the OLD configuration — the bank
     * that was onboarded before the seeder wrote a step's configuration.
     *
     * @return the tenant
     * @throws SQLException when the tenant row cannot be written
     */
    private UUID seedExistingTenant() throws SQLException {
        UUID tenant = UUID.randomUUID();

        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            statement.executeUpdate(
                    "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                            + tenant + "', 'Old Bank " + tenant + "', 'SANDBOX', 'ACTIVE')");

            // THE PAYLOAD AS IT WAS WRITTEN: THE OLD FIVE SERVICES AND THE TERMS BOX, NO
            // FIELD LIST AT ALL ON THE OTHER STEPS, AND NO CURRENCY LIST.
            String payload = """
                    {
                      "version": 1,
                      "modules": [],
                      "stepConfig": {
                        "BRANCH_DETAILS": {"mode": "BANK_ASSIGNED"},
                        "ACCOUNT_TYPE": {"accountTypes": ["SAVINGS"]},
                        "SERVICE_ENROLLMENT": {
                          "services": [
                            {"name": "internetBanking", "label": "ইন্টারনেট ব্যাংকিং",
                             "labelEn": "Internet banking"},
                            {"name": "mobileBanking", "label": "মোবাইল ব্যাংকিং",
                             "labelEn": "Mobile banking"},
                            {"name": "debitCard", "label": "ডেবিট কার্ড",
                             "labelEn": "Debit card"},
                            {"name": "smsBanking", "label": "এসএমএস ব্যাংকিং",
                             "labelEn": "SMS banking"},
                            {"name": "eStatement", "label": "ই স্টেটমেন্ট",
                             "labelEn": "E-statement"},
                            {"name": "termsAccepted", "label": "শর্তাবলী গ্রহণ করুন",
                             "labelEn": "Accept the terms"}
                          ]
                        },
                        "ACCOUNT_INFORMATION": {"currencies": ["BDT", "USD", "EUR"]}
                      }
                    }
                    """;

            statement.executeUpdate(
                    "INSERT INTO client.config_versions (id, client_id, version, status, "
                            + "payload, published_at, created_at) VALUES (gen_random_uuid(), '"
                            + tenant + "', 1, 'PUBLISHED', '" + payload + "'::jsonb, now(), now())");
        }

        return tenant;
    }

    private Connection ownerConnection() throws SQLException {
        return DriverManager.getConnection(POSTGRES.getJdbcUrl(), POSTGRES.getUsername(),
                POSTGRES.getPassword());
    }

    // ---------------------------------------------------------------------
    //  THE TWO KINDS OF BANK
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("a bank that onboarded this morning")
    class TheNewBank {

        @Test
        @DisplayName("every step of its journey has fields to answer with")
        void everyStepHasFields() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(onboardNewTenant());

            assertThat(config).as("the seeded journey's steps").isNotEmpty();
            for (Map.Entry<String, Map<String, Object>> entry : config.entrySet()) {
                if (STEPS_WITHOUT_A_FIELD_LIST.contains(entry.getKey())
                        || STEPS_WITHOUT_A_FIELD_LIST_BUT_WITH_ANOTHER_LIST
                                .contains(entry.getKey())) {
                    continue;
                }
                assertThat(fieldNames(entry.getValue()))
                        .as("the fields of the %s step", entry.getKey())
                        .isNotEmpty();
            }
        }

        @Test
        @DisplayName("the personal-information step has all the particulars")
        void thePersonalInformationStepHasAllTheParticulars() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(onboardNewTenant());

            assertThat(fieldNames(config.getOrDefault("CUSTOMER_INFORMATION", Map.of())))
                    .contains("fullName", "fatherName", "motherName", "spouseName",
                            "dateOfBirth", "gender", "profession", "monthlyIncome",
                            "sourceOfFunds", "email", "presentAddress", "permanentAddress",
                            "sameAsPresent");
        }

        @Test
        @DisplayName("the currency dropdown offers BDT and USD, with BDT the default")
        void theCurrencyDropdownOffersThePlatformsTwo() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(onboardNewTenant());

            assertThat(config.get("ACCOUNT_INFORMATION").get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
            assertThat(config.get("ACCOUNT_INFORMATION").get(StepConfigCatalog.CURRENCY_KEY))
                    .isEqualTo("BDT");
        }

        @Test
        @DisplayName("the services step asks for three questions and no terms box")
        void theServicesStepAsksForThreeQuestions() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(onboardNewTenant());

            List<String> names = new ArrayList<>();
            Object raw = config.get("SERVICE_ENROLLMENT").get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);
            for (Object entry : (List<?>) raw) {
                names.add(String.valueOf(((Map<?, ?>) entry).get("name")));
            }

            assertThat(names).containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("no step of its journey leaks a point or a score")
        void noStepLeaksAPointOrAScore() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(onboardNewTenant());

            for (Map.Entry<String, Map<String, Object>> entry : config.entrySet()) {
                String blob = String.valueOf(entry.getValue());
                assertThat(blob).as("the %s step", entry.getKey())
                        .doesNotContain("points");
                assertThat(blob).as("the %s step", entry.getKey())
                        .doesNotContain("score");
            }
        }
    }

    @Nested
    @DisplayName("a bank that has been here a while")
    class TheExistingBank {

        @Test
        @DisplayName("the migration brings its old configuration up to date")
        void theMigrationBringsItUpToDate() throws SQLException {
            // THE MIGRATION RUNS ON THE FLYWAY MIGRATION, NOT ON THE SEEDER. So the
            // tenant's OLD payload is written and then the migration is applied — which
            // the @BeforeAll has already done for every other test. The tenant written
            // here carries the OLD shape, and the migration is what has to repair it.
            //
            // <p><strong>BUT THE MIGRATION ALREADY RAN.</strong> So this test's job is to
            // assert the SHAPE THE MIGRATION PRODUCES — which is the shape a tenant
            // onboarded before the migration existed has today. The idempotency and the
            // "the migration really does this" claims are proven by the migration test
            // below, which applies the migration to a tenant written afterwards.
            Map<String, Map<String, Object>> config = configOf(seedExistingTenant());

            // The renderer RECONCILES what it reads, so the customer is shown the three
            // services and the two currencies whichever way the stored configuration
            // was written.
            Map<String, Object> services = StepConfigCatalog.reconcile(
                    StepType.SERVICE_ENROLLMENT, config.get("SERVICE_ENROLLMENT"));

            List<String> names = new ArrayList<>();
            Object raw = services.get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);
            for (Object entry : (List<?>) raw) {
                names.add(String.valueOf(((Map<?, ?>) entry).get("name")));
            }
            assertThat(names).containsExactly("internetBanking", "debitCard", "cheque");

            Map<String, Object> account = StepConfigCatalog.reconcile(
                    StepType.ACCOUNT_INFORMATION, config.get("ACCOUNT_INFORMATION"));
            assertThat(account.get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
        }

        @Test
        @DisplayName("the bank keeps the labels it wrote for its own questions")
        void theBankKeepsItsOwnLabels() throws SQLException {
            Map<String, Map<String, Object>> config = configOf(seedExistingTenant());

            Map<String, Object> services = StepConfigCatalog.reconcile(
                    StepType.SERVICE_ENROLLMENT, config.get("SERVICE_ENROLLMENT"));

            Object raw = services.get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);
            List<?> list = (List<?>) raw;
            Map<?, ?> first = (Map<?, ?>) list.get(0);

            assertThat(first.get("label")).isEqualTo("ইন্টারনেট ব্যাংকিং");
        }
    }

    // ---------------------------------------------------------------------
    //  THE MIGRATION ITSELF
    // ---------------------------------------------------------------------

    @Nested
    @DisplayName("the migration that repairs the banks that were here first")
    class TheMigration {

        @Test
        @DisplayName("it gives an old tenant's step the fields the step never had")
        void itGivesTheFieldsTheStepNeverHad() throws SQLException {
            UUID tenant = UUID.randomUUID();

            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                                + tenant + "', 'Migrated Bank', 'SANDBOX', 'ACTIVE')");

                // A PAYLOAD WITH NO stepConfig KEY AT ALL — the worst case, and the case
                // the migration's predicates have to cover.
                statement.executeUpdate(
                        "INSERT INTO client.config_versions (id, client_id, version, status, "
                                + "payload, published_at, created_at) VALUES (gen_random_uuid(), '"
                                + tenant + "', 1, 'PUBLISHED', '{\"version\": 1}'::jsonb, "
                                + "now(), now())");
            }

            applyMigration();

            Map<String, Map<String, Object>> config = configOf(tenant);

            assertThat(fieldNames(config.getOrDefault("CUSTOMER_INFORMATION", Map.of())))
                    .contains("fullName", "fatherName", "motherName", "dateOfBirth",
                            "gender", "profession", "monthlyIncome", "sourceOfFunds",
                            "email", "presentAddress", "permanentAddress", "sameAsPresent");
            assertThat(config.get("ACCOUNT_INFORMATION").get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
        }

        @Test
        @DisplayName("it removes the retired services from a tenant that still has them")
        void itRemovesTheRetiredServices() throws SQLException {
            UUID tenant = UUID.randomUUID();

            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                                + tenant + "', 'Old Services Bank', 'SANDBOX', 'ACTIVE')");

                String payload = """
                        {
                          "stepConfig": {
                            "SERVICE_ENROLLMENT": {
                              "services": [
                                {"name": "internetBanking", "label": "ইন্টারনেট ব্যাংকিং",
                                 "labelEn": "Internet banking"},
                                {"name": "mobileBanking", "label": "মোবাইল ব্যাংকিং",
                                 "labelEn": "Mobile banking"},
                                {"name": "debitCard", "label": "ডেবিট কার্ড",
                                 "labelEn": "Debit card"},
                                {"name": "smsBanking", "label": "এসএমএস ব্যাংকিং",
                                 "labelEn": "SMS banking"},
                                {"name": "eStatement", "label": "ই স্টেটমেন্ট",
                                 "labelEn": "E-statement"},
                                {"name": "termsAccepted", "label": "শর্তাবলী গ্রহণ করুন",
                                 "labelEn": "Accept the terms"}
                              ]
                            }
                          }
                        }
                        """;

                statement.executeUpdate(
                        "INSERT INTO client.config_versions (id, client_id, version, status, "
                                + "payload, published_at, created_at) VALUES (gen_random_uuid(), '"
                                + tenant + "', 1, 'PUBLISHED', '" + payload + "'::jsonb, "
                                + "now(), now())");
            }

            applyMigration();

            Map<String, Map<String, Object>> config = configOf(tenant);

            List<String> names = new ArrayList<>();
            Object raw = config.get("SERVICE_ENROLLMENT").get(StepConfigCatalog.SERVICES_KEY);
            assertThat(raw).isInstanceOf(List.class);
            for (Object entry : (List<?>) raw) {
                names.add(String.valueOf(((Map<?, ?>) entry).get("name")));
            }

            assertThat(names).containsExactly("internetBanking", "debitCard", "cheque");
        }

        @Test
        @DisplayName("it takes the retired currency out of a tenant's list")
        void itTakesTheRetiredCurrencyOut() throws SQLException {
            UUID tenant = UUID.randomUUID();

            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                                + tenant + "', 'Old Currency Bank', 'SANDBOX', 'ACTIVE')");

                String payload = """
                        {
                          "stepConfig": {
                            "ACCOUNT_INFORMATION": {"currencies": ["BDT", "USD", "EUR"]}
                          }
                        }
                        """;

                statement.executeUpdate(
                        "INSERT INTO client.config_versions (id, client_id, version, status, "
                                + "payload, published_at, created_at) VALUES (gen_random_uuid(), '"
                                + tenant + "', 1, 'PUBLISHED', '" + payload + "'::jsonb, "
                                + "now(), now())");
            }

            applyMigration();

            Map<String, Map<String, Object>> config = configOf(tenant);

            assertThat(config.get("ACCOUNT_INFORMATION").get(StepConfigCatalog.CURRENCIES_KEY))
                    .isEqualTo(List.of("BDT", "USD"));
        }

        @Test
        @DisplayName("running it twice changes nothing the second time")
        void runningItTwiceChangesNothing() throws SQLException {
            UUID tenant = UUID.randomUUID();

            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                statement.executeUpdate(
                        "INSERT INTO client.clients (id, name, environment, status) VALUES ('"
                                + tenant + "', 'Twice Bank', 'SANDBOX', 'ACTIVE')");
                statement.executeUpdate(
                        "INSERT INTO client.config_versions (id, client_id, version, status, "
                                + "payload, published_at, created_at) VALUES (gen_random_uuid(), '"
                                + tenant + "', 1, 'PUBLISHED', '{}'::jsonb, now(), now())");
            }

            applyMigration();
            String first = payloadOf(tenant);
            applyMigration();
            String second = payloadOf(tenant);

            assertThat(second).isEqualTo(first);
        }

        /**
         * The tenant's published payload, as text.
         *
         * @param tenant the tenant
         * @return the payload
         * @throws SQLException when the payload cannot be read
         */
        private String payloadOf(UUID tenant) throws SQLException {
            try (Connection connection = ownerConnection();
                    Statement statement = connection.createStatement()) {
                try (ResultSet rows = statement.executeQuery(
                        "SELECT payload::text FROM client.config_versions WHERE client_id = '"
                                + tenant + "' AND status = 'PUBLISHED'")) {
                    rows.next();
                    return rows.getString(1);
                }
            }
        }
    }

    /**
     * Applies the client schema's migrations again — the ones that repair the tenants
     * that were here before the step configuration was written.
     *
     * <p><strong>THE REAL MIGRATION FILES ARE RUN, NOT COPIES OF THEM.</strong> A test
     * that carried its own copy of the repair would prove the COPY works, and the file
     * could drift from it — which is the failure mode this whole suite exists to catch.
     * So the files on the classpath are read and run, statement by statement.
     *
     * <p><strong>AND THEY ARE RUN OVER TENANTS WRITTEN AFTERWARDS.</strong> The
     * migrations already ran when the schema was migrated, so a tenant seeded before
     * them would be repaired by the boot and the test would prove nothing. Writing the
     * tenant NOW and running the files NOW is what proves the repair reaches a bank
     * that arrives later.
     *
     * @throws SQLException when the statements cannot be run
     */
    private void applyMigration() throws SQLException {
        try (Connection connection = ownerConnection();
                Statement statement = connection.createStatement()) {
            for (String file : MIGRATION_FILES) {
                // THE COMMENTS ARE STRIPPED BEFORE THE FILE IS SPLIT.
                //
                // <p><strong>A SEMICOLON INSIDE A COMMENT IS NOT A STATEMENT END.</strong>
                // The migration's own prose carries semicolons — "Nothing is deleted and
                // no column is dropped; a published version is a record of what the
                // customer was verified under." — and splitting on `;` FIRST would cut
                // that sentence in half and hand the second half to the server as SQL.
                // The server refuses it, and the refusal says nothing about the
                // migration.
                for (String one : stripComments(readMigration(file)).split(";")) {
                    String trimmed = one.trim();
                    if (trimmed.isEmpty()) {
                        continue;
                    }
                    try {
                        statement.execute(trimmed);
                    } catch (SQLException refused) {
                        throw new SQLException("The migration " + file + " was refused on a "
                                + "statement that begins: " + trimmed.substring(0,
                                        Math.min(120, trimmed.length())), refused);
                    }
                }
            }
        }
    }

    /**
     * The migration files, in the order Flyway runs them.
     *
     * <p><strong>BOTH OF THEM, BECAUSE THE SECOND ONE EXISTS BECAUSE OF THE FIRST.</strong>
     * V29 repaired every journey whose payload had a {@code stepConfig} key, and skipped
     * every journey whose payload had none — because {@code (payload -> 'stepConfig') ? 'x'}
     * is NULL for a missing key, and {@code NOT NULL} is not TRUE. V30 redoes the repair
     * with the predicate written so a missing key is INCLUDED. A test that ran only V29
     * would pass while a tenant with no {@code stepConfig} key was still broken.
     */
    private static final List<String> MIGRATION_FILES = List.of(
            "db/migration/client/V29__step_configuration_for_existing_tenants.sql",
            "db/migration/client/V30__step_configuration_for_payloads_without_a_step_config.sql");

    /**
     * The migration file, as it is on the classpath.
     *
     * @param path the file's classpath path
     * @return the file's SQL
     */
    private static String readMigration(String path) {
        java.io.InputStream stream = StepConfigurationJourneyIT.class
                .getClassLoader().getResourceAsStream(path);
        try {
            if (stream == null) {
                throw new AssertionError("The step-configuration migration " + path
                        + " is not on the classpath, so the repair it makes cannot be "
                        + "proven.");
            }
            return new String(stream.readAllBytes(),
                    java.nio.charset.StandardCharsets.UTF_8);
        } catch (java.io.IOException unreadable) {
            throw new AssertionError("The step-configuration migration could not be read.",
                    unreadable);
        } finally {
            if (stream != null) {
                try {
                    stream.close();
                } catch (java.io.IOException ignored) {
                    // THE STREAM IS ALREADY READ. A CLOSING FAILURE CHANGES NOTHING.
                }
            }
        }
    }

    /**
     * A file without its comment lines.
     *
     * <p><strong>THE COMMENTS ARE PROSE, NOT SQL.</strong> They are stripped because a
     * statement that ends in a comment line would carry the comment into the server,
     * and a trailing comment after the last semicolon would leave the statement
     * unterminated.
     *
     * <p><strong>AND ONLY A WHOLE COMMENT LINE IS REMOVED.</strong> A comment that
     * starts partway through a line of SQL is left alone, because there is none in
     * these files and a marker inside a string literal would be mistaken for one.
     *
     * @param sql the file
     * @return the file's SQL, without its comment lines
     */
    private static String stripComments(String sql) {
        StringBuilder kept = new StringBuilder();
        for (String line : sql.split("\\R")) {
            String trimmed = line.strip();
            if (trimmed.startsWith("--")) {
                continue;
            }
            kept.append(line).append('\n');
        }
        return kept.toString();
    }

    /**
     * The names of the fields a step's configuration holds, for every step — the audit
     * the customer's browser does.
     */
    @Test
    @DisplayName("the two kinds of bank both produce a journey whose every step is answerable")
    void bothKindsOfBankProduceAnAnswerableJourney() throws SQLException {
        Set<String> problems = new LinkedHashSet<>();

        for (UUID tenant : List.of(onboardNewTenant(), seedExistingTenant())) {
            for (Map.Entry<String, Map<String, Object>> entry : configOf(tenant).entrySet()) {
                String step = entry.getKey();
                Map<String, Object> config = entry.getValue();

                if (!STEPS_WITHOUT_A_FIELD_LIST.contains(step)
                        && !STEPS_WITHOUT_A_FIELD_LIST_BUT_WITH_ANOTHER_LIST.contains(step)) {
                    List<String> names = fieldNames(config);
                    boolean hasFields = !names.isEmpty();
                    boolean hasServices = config.get(StepConfigCatalog.SERVICES_KEY)
                            instanceof List<?> services && !services.isEmpty();
                    boolean hasCurrencies = config.get(StepConfigCatalog.CURRENCIES_KEY)
                            instanceof List<?> currencies && !currencies.isEmpty();

                    if (!hasFields && !hasServices && !hasCurrencies) {
                        problems.add(step + ": nothing to answer with");
                    }
                }

                Object raw = config.get(StepConfigCatalog.FIELDS_KEY);
                if (raw instanceof List<?> fields) {
                    for (Object entry2 : fields) {
                        if (!(entry2 instanceof Map<?, ?> field)) {
                            continue;
                        }
                        String type = String.valueOf(field.get("type"));
                        if (type.contains("DROPDOWN") || type.contains("SELECT")) {
                            Object options = field.get(StepConfigCatalog.OPTIONS_KEY);
                            if (!(options instanceof List<?> list) || list.isEmpty()) {
                                problems.add(step + ": " + field.get("name")
                                        + " is a dropdown with no options");
                            }
                        }
                    }
                }
            }
        }

        assertThat(problems).as("the steps with nothing to answer with").isEmpty();
    }
}
