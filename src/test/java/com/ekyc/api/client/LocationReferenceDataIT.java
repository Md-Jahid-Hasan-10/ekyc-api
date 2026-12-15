package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;

import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.testcontainers.containers.PostgreSQLContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.utility.MountableFile;
import com.ekyc.api.common.FlywayFactory;
import com.ekyc.api.common.SchemaDataSourceConfig;
import com.ekyc.api.common.SchemaDataSourceProperties;

/**
 * Proves the LOCATION REFERENCE DATA is right: Bangladesh has 64 districts, every thana
 * belongs to a district that exists, and a district's thana list is exactly its own thanas.
 *
 * <p><strong>WHY THIS IS AN INTEGRATION TEST AND NOT A UNIT TEST.</strong> The data is the
 * thing under test, and the data lives in a migration. A unit test with a mocked
 * repository would prove that the repository's SQL returns what the mock was told to
 * return — which is a statement about the mock. So the real migrations run, and the real
 * tables are read.
 *
 * <p><strong>WHY THE COUNTS ARE ASSERTED RATHER THAN A SAMPLE.</strong> "64 districts" is
 * the country's number, and a dataset that lost one district would still let every other
 * assertion pass. So the whole list is counted, every thana is checked for a parent, and
 * every district is asked for its thanas.
 *
 * <p><strong>AND THE DUPLICATES ARE CHECKED, BECAUSE A DUPLICATE IS INVISIBLE IN A
 * LIST.</strong> Two rows with the same name read as one row to a customer scrolling a
 * dropdown, and a code that appears twice would make the validation ambiguous — so the
 * codes are checked for uniqueness too, not just the names.
 */
@Testcontainers
class LocationReferenceDataIT {

    @Container
    static final PostgreSQLContainer<?> POSTGRES = new PostgreSQLContainer<>("postgres:16-alpine")
            .withDatabaseName("ekyc")
            .withUsername("ek_admin")
            .withPassword("ek_admin")
            .withCopyFileToContainer(
                    MountableFile.forClasspathResource("db/test-schema-init.sql"),
                    "/docker-entrypoint-initdb.d/10-test-schemas.sql");

    /**
     * How many districts Bangladesh has.
     *
     * <p>The number is the country's, not the dataset's — and the dataset is checked
     * against it, which is the whole point of counting rather than reading a sentence.
     */
    private static final int BANGLADESH_DISTRICTS = 64;

    @BeforeAll
    static void migrate() {
        SchemaDataSourceProperties properties = new SchemaDataSourceProperties();
        properties.setUrl(POSTGRES.getJdbcUrl());
        properties.setOwnerUsername(POSTGRES.getUsername());
        properties.setOwnerPassword(POSTGRES.getPassword());
        properties.setOwnerUsernames(java.util.Map.of("client", POSTGRES.getUsername()));
        properties.setOwnerPasswords(java.util.Map.of("client", POSTGRES.getPassword()));

        java.util.Map<String, DataSource> ownerDataSources =
                new SchemaDataSourceConfig().schemaOwnerDataSources(properties);

        Flyway flyway = new FlywayFactory()
                .schemaFlyways(ownerDataSources, properties)
                .get("client");
        flyway.migrate();
    }

    // -------------------------------------------------------------------------
    //  The reference data
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("Bangladesh has 64 districts")
    void thereAreSixtyFourDistricts() throws SQLException {
        assertThat(districtCodes().size())
                .as("Bangladesh has %d districts", BANGLADESH_DISTRICTS)
                .isEqualTo(BANGLADESH_DISTRICTS);
    }

    @Test
    @DisplayName("every district has a code, an English name and a Bangla name")
    void everyDistrictIsComplete() throws SQLException {
        List<String[]> districts = rows(
                "SELECT code, name, name_bn FROM client.locations_districts ORDER BY code");

        assertThat(districts).isNotEmpty();

        for (String[] district : districts) {
            assertThat(district[0]).as("a district's code must not be blank").isNotBlank();
            assertThat(district[1]).as("%s's English name must not be blank", district[0])
                    .isNotBlank();
            assertThat(district[2]).as("%s's Bangla name must not be blank", district[0])
                    .isNotBlank();
        }
    }

    @Test
    @DisplayName("no two districts share a name")
    void noTwoDistrictsShareAName() throws SQLException {
        List<String> names = column(
                "SELECT name FROM client.locations_districts");

        assertThat(new HashSet<>(names))
                .as("a customer scrolling the district dropdown sees the NAMES, so two "
                        + "districts with one name are two districts and one entry")
                .hasSameSizeAs(names);
    }

    @Test
    @DisplayName("no two districts share a code")
    void noTwoDistrictsShareACode() throws SQLException {
        List<String> codes = column("SELECT code FROM client.locations_districts");

        assertThat(new HashSet<>(codes))
                .as("a code that appears twice makes the validation ambiguous")
                .hasSameSizeAs(codes);
    }

    @Test
    @DisplayName("every thana belongs to a district that EXISTS")
    void everyThanaHasADistrictThatExists() throws SQLException {
        Set<String> districts = new HashSet<>(districtCodes());

        List<String[]> thanas = rows(
                "SELECT code, district_code FROM client.locations_thanas ORDER BY code");

        assertThat(thanas).as("Bangladesh has hundreds of thanas").isNotEmpty();

        List<String> orphans = new ArrayList<>();
        for (String[] thana : thanas) {
            if (!districts.contains(thana[1])) {
                orphans.add(thana[0] + " -> " + thana[1]);
            }
        }

        assertThat(orphans)
                .as("a thana whose district does not exist cannot be chosen — the "
                        + "administrator's dropdown would offer it and the save would refuse it")
                .isEmpty();
    }

    @Test
    @DisplayName("no two thanas share a code")
    void noTwoThanasShareACode() throws SQLException {
        List<String> codes = column("SELECT code FROM client.locations_thanas");

        assertThat(new HashSet<>(codes)).hasSameSizeAs(codes);
    }

    @Test
    @DisplayName("no two thanas of the SAME district share a name")
    void noTwoThanasOfOneDistrictShareAName() throws SQLException {
        List<String[]> thanas = rows(
                "SELECT district_code, name FROM client.locations_thanas ORDER BY code");

        Set<String> seen = new HashSet<>();
        List<String> duplicates = new ArrayList<>();
        for (String[] thana : thanas) {
            String key = thana[0] + "/" + thana[1].toLowerCase(java.util.Locale.ROOT);
            if (!seen.add(key)) {
                duplicates.add(key);
            }
        }

        assertThat(duplicates)
                .as("two thanas of one district with one name are two entries and one "
                        + "answer")
                .isEmpty();
    }

    @Test
    @DisplayName("EVERY district has at least one thana — a district with none cannot be answered")
    void everyDistrictHasAtLeastOneThana() throws SQLException {
        Set<String> districts = new HashSet<>(districtCodes());

        List<String> withThanas = column(
                "SELECT DISTINCT district_code FROM client.locations_thanas");

        List<String> empty = new ArrayList<>(districts);
        empty.removeAll(withThanas);

        assertThat(empty)
                .as("the customer picks a district and then a thana of it; a district with "
                        + "no thana is a dead end")
                .isEmpty();
    }

    // -------------------------------------------------------------------------
    //  The repository's answers
    // -------------------------------------------------------------------------

    /**
     * The repository under test, over the real migrated tables.
     */
    private static LocationRepository repository() {
        org.springframework.jdbc.datasource.DriverManagerDataSource dataSource =
                new org.springframework.jdbc.datasource.DriverManagerDataSource();
        dataSource.setDriverClassName("org.postgresql.Driver");
        dataSource.setUrl(POSTGRES.getJdbcUrl());
        dataSource.setUsername(POSTGRES.getUsername());
        dataSource.setPassword(POSTGRES.getPassword());

        return new LocationRepository(
                new org.springframework.jdbc.core.JdbcTemplate(dataSource));
    }

    @Test
    @DisplayName("a district's thana list returns ONLY its own thanas")
    void aDistrictsThanaListReturnsOnlyItsThanas() throws SQLException {
        LocationRepository repository = repository();

        List<LocationRepository.Location> districts = repository.findDistricts();
        assertThat(districts).hasSize(BANGLADESH_DISTRICTS);

        for (LocationRepository.Location district : districts) {
            List<LocationRepository.Location> thanas = repository.findThanasOf(district.code());

            assertThat(thanas)
                    .as("%s must have thanas", district.code())
                    .isNotEmpty();

            for (LocationRepository.Location thana : thanas) {
                String owning = repository.districtOfThana(thana.code());

                assertThat(owning)
                        .as("%s came out of %s's list, so it must belong to %s",
                                thana.code(), district.code(), district.code())
                        .isEqualTo(district.code());
            }
        }
    }

    @Test
    @DisplayName("the thanas of a district are the SAME thanas the database holds for it")
    void aDistrictsThanaListIsTheDatabasesAnswer() throws SQLException {
        LocationRepository repository = repository();

        for (String district : districtCodes()) {
            Set<String> fromRepository = new HashSet<>();
            for (LocationRepository.Location thana : repository.findThanasOf(district)) {
                fromRepository.add(thana.code());
            }

            Set<String> fromDatabase = new HashSet<>(column(
                    "SELECT code FROM client.locations_thanas WHERE district_code = '"
                            + district + "'"));

            assertThat(fromRepository)
                    .as("%s's thana list must be exactly the thanas the table holds for it",
                            district)
                    .isEqualTo(fromDatabase);
        }
    }

    @Test
    @DisplayName("a thana's OWNING district is the district it was asked about")
    void aThanasOwningDistrictIsReadFromTheTable() throws SQLException {
        LocationRepository repository = repository();

        List<String[]> thanas = rows(
                "SELECT code, district_code FROM client.locations_thanas ORDER BY code");

        for (String[] thana : thanas) {
            assertThat(repository.districtOfThana(thana[0]))
                    .as("%s belongs to %s", thana[0], thana[1])
                    .isEqualTo(thana[1]);
        }
    }

    @Test
    @DisplayName("a district that does not exist is REFUSED, not guessed at")
    void anUnknownDistrictIsRefused() throws SQLException {
        LocationRepository repository = repository();

        assertThat(repository.districtExists("D99")).isFalse();
        assertThat(repository.districtExists("D01")).isTrue();
        assertThat(repository.districtOfThana("D99-9999")).isNull();
    }

    @Test
    @DisplayName("every district carries a Bangla name, and every thana too")
    void everyPlaceCarriesABanglaName() throws SQLException {
        LocationRepository repository = repository();

        for (LocationRepository.Location district : repository.findDistricts()) {
            assertThat(repository.nameOfDistrictInBangla(district.code()))
                    .as("%s's Bangla name must be there — a customer reads in Bangla",
                            district.code())
                    .isNotBlank();
        }

        for (String district : districtCodes()) {
            for (LocationRepository.Location thana : repository.findThanasOf(district)) {
                assertThat(repository.nameOfThanaInBangla(thana.code()))
                        .as("%s's Bangla name must be there", thana.code())
                        .isNotBlank();
            }
        }
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    private static List<String> districtCodes() throws SQLException {
        return column("SELECT code FROM client.locations_districts ORDER BY code");
    }

    private static List<String> column(String sql) throws SQLException {
        List<String> values = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                values.add(resultSet.getString(1));
            }
        }
        return values;
    }

    private static List<String[]> rows(String sql) throws SQLException {
        List<String[]> rows = new ArrayList<>();
        try (Connection connection = DriverManager.getConnection(
                POSTGRES.getJdbcUrl(), POSTGRES.getUsername(), POSTGRES.getPassword());
             Statement statement = connection.createStatement();
             ResultSet resultSet = statement.executeQuery(sql)) {
            while (resultSet.next()) {
                String[] row = new String[resultSet.getMetaData().getColumnCount()];
                for (int i = 0; i < row.length; i++) {
                    row[i] = resultSet.getString(i + 1);
                }
                rows.add(row);
            }
        }
        return rows;
    }
}
