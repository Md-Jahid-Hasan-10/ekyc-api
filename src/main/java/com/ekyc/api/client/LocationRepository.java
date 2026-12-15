package com.ekyc.api.client;

import java.util.ArrayList;
import java.util.List;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Repository;

/**
 * The reference data of where a branch can be — the districts of Bangladesh and the
 * thanas inside them.
 *
 * <p><strong>THIS IS GLOBAL REFERENCE DATA, AND IT IS NOT TENANT-SCOPED.</strong> The
 * districts and thanas of a country do not belong to a bank: every bank in Bangladesh
 * offers branches in the same 64 districts and the same 611 thanas. So the tables carry
 * NO ROW LEVEL SECURITY, and the queries here name no tenant — a district is a district
 * whichever bank is asking.
 *
 * <p><strong>AND THAT IS WHY THE POLICY IS ABSENT, DELIBERATELY.</strong> Every other
 * table in the {@code client} schema is behind FORCE ROW LEVEL SECURITY keyed on
 * {@code current_setting('app.client_id')}. A policy on reference data would be a policy
 * that fails closed on a connection with no tenant set — and the reference data is read
 * on connections that have no tenant, because the tenant has nothing to do with it. The
 * read would return zero rows silently, and the customer's district dropdown would be
 * empty with no error anywhere. See the migration
 * {@code V27__bangladesh_locations_reference_data.sql}, whose header records the same
 * decision.
 *
 * <p><strong>ONLY IDS AND NAMES ARE READ.</strong> The customer and the administrator
 * are both shown a list of places to pick from, and a place is a name and an
 * identifier. Nothing else about a district is carried, because there is nothing else
 * about a district to carry.
 */
@Repository
public class LocationRepository {

    /**
     * Every district, in the order they are offered.
     *
     * <p>Ordered by name, because the customer reads the list rather than scanning it
     * for a code — and the name is the thing they are scanning for.
     */
    private static final String SELECT_DISTRICTS = """
            SELECT code, name, name_bn
            FROM client.locations_districts
            ORDER BY name
            """;

    /**
     * The thanas of one district.
     *
     * <p>The district is named in the WHERE clause, so a thana can only ever be read
     * through the district it belongs to — the same rule the cascade is built on.
     */
    private static final String SELECT_THANAS_OF_DISTRICT = """
            SELECT code, name, name_bn
            FROM client.locations_thanas
            WHERE district_code = ?
            ORDER BY name
            """;

    /**
     * The name of a district.
     *
     * <p>Used when a branch is written, so that the branch carries the reference data's
     * name rather than a name the request chose.
     */
    private static final String DISTRICT_NAME = """
            SELECT name
            FROM client.locations_districts
            WHERE code = ?
            LIMIT 1
            """;

    /**
     * The name of a thana.
     */
    private static final String THANA_NAME = """
            SELECT name
            FROM client.locations_thanas
            WHERE code = ?
            LIMIT 1
            """;

    /**
     * The Bangla name of a district.
     */
    private static final String DISTRICT_NAME_BN = """
            SELECT name_bn
            FROM client.locations_districts
            WHERE code = ?
            LIMIT 1
            """;

    /**
     * The Bangla name of a thana.
     */
    private static final String THANA_NAME_BN = """
            SELECT name_bn
            FROM client.locations_thanas
            WHERE code = ?
            LIMIT 1
            """;

    /**
     * Whether a district exists.
     *
     * <p>Used by the validation, which must not accept a district that is not one of
     * the country's.
     */
    private static final String DISTRICT_EXISTS = """
            SELECT 1
            FROM client.locations_districts
            WHERE code = ?
            LIMIT 1
            """;

    /**
     * Whether a thana exists, and which district it belongs to.
     *
     * <p>The district comes back with it, because the validation is not "does this thana
     * exist" — it is "does this thana belong to the district that was chosen". One query
     * answers both, and a query that answers both cannot have them disagree.
     */
    private static final String THANA_DISTRICT = """
            SELECT district_code
            FROM client.locations_thanas
            WHERE code = ?
            LIMIT 1
            """;

    private final JdbcTemplate clientJdbcTemplate;

    public LocationRepository(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate) {
        this.clientJdbcTemplate = clientJdbcTemplate;
    }

    /**
     * Every district of the country.
     *
     * @return the districts, ordered by name
     */
    public List<Location> findDistricts() {
        List<Location> districts = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_DISTRICTS, resultSet -> {
            districts.add(new Location(
                    resultSet.getString("code"),
                    resultSet.getString("name"),
                    resultSet.getString("name_bn")));
        });
        return districts;
    }

    /**
     * The thanas of one district.
     *
     * @param districtCode the district
     * @return the district's thanas, ordered by name
     */
    public List<Location> findThanasOf(String districtCode) {
        List<Location> thanas = new ArrayList<>();
        clientJdbcTemplate.query(SELECT_THANAS_OF_DISTRICT, resultSet -> {
            thanas.add(new Location(
                    resultSet.getString("code"),
                    resultSet.getString("name"),
                    resultSet.getString("name_bn")));
        }, districtCode);
        return thanas;
    }

    /**
     * Whether a district is one of the country's.
     *
     * @param districtCode the district's code
     * @return true when the district exists
     */
    public boolean districtExists(String districtCode) {
        if (districtCode == null || districtCode.isBlank()) {
            return false;
        }
        return !clientJdbcTemplate.query(
                DISTRICT_EXISTS,
                (resultSet, rowNum) -> resultSet.getInt(1),
                districtCode).isEmpty();
    }

    /**
     * The name of a district, as the reference data spells it.
     *
     * <p><strong>THE NAME COMES FROM HERE AND NOT FROM THE REQUEST.</strong> A bank may
     * write a district's name its own way in its own prose, but the PLACE is the
     * platform's, and the platform spells it one way. So the name written onto a branch
     * is the reference data's name — and a request that names a district cannot rename
     * it.
     *
     * @param districtCode the district's code, or null
     * @return the district's name, or null when there is no such district
     */
    public String nameOfDistrict(String districtCode) {
        return nameOf(DISTRICT_NAME, districtCode);
    }

    /**
     * The name of a district in Bangla.
     *
     * @param districtCode the district's code, or null
     * @return the district's Bangla name, or null
     */
    public String nameOfDistrictInBangla(String districtCode) {
        return nameOf(DISTRICT_NAME_BN, districtCode);
    }

    /**
     * The name of a thana, as the reference data spells it.
     *
     * @param thanaCode the thana's code, or null
     * @return the thana's name, or null when there is no such thana
     */
    public String nameOfThana(String thanaCode) {
        return nameOf(THANA_NAME, thanaCode);
    }

    /**
     * The name of a thana in Bangla.
     *
     * @param thanaCode the thana's code, or null
     * @return the thana's Bangla name, or null
     */
    public String nameOfThanaInBangla(String thanaCode) {
        return nameOf(THANA_NAME_BN, thanaCode);
    }

    /**
     * One name, looked up by a code.
     *
     * @param sql the query that reads the name
     * @param code the code
     * @return the name, or null
     */
    private String nameOf(String sql, String code) {
        if (code == null || code.isBlank()) {
            return null;
        }
        List<String> found = new ArrayList<>();
        clientJdbcTemplate.query(sql, resultSet -> {
            found.add(resultSet.getString(1));
        }, code);
        return found.stream().findFirst().orElse(null);
    }

    /**
     * The district a thana belongs to.
     *
     * @param thanaCode the thana's code
     * @return the district's code, or null when there is no such thana
     */
    public String districtOfThana(String thanaCode) {
        if (thanaCode == null || thanaCode.isBlank()) {
            return null;
        }
        List<String> found = new ArrayList<>();
        clientJdbcTemplate.query(THANA_DISTRICT, resultSet -> {
            found.add(resultSet.getString("district_code"));
        }, thanaCode);
        return found.stream().findFirst().orElse(null);
    }

    /**
     * One place — a district, or a thana.
     *
     * <p><strong>THE SAME SHAPE FOR BOTH, BECAUSE THE CALLER DOES NOT NEED TO KNOW
     * WHICH IT IS.</strong> The district dropdown and the thana dropdown are both lists of
     * places, and the customer reads them the same way.
     *
     * @param code   the place's code — {@code D01} for a district, {@code D01-0007} for
     *               a thana
     * @param name   the place's name, in English
     * @param nameBn the place's name, in Bangla
     */
    public record Location(String code, String name, String nameBn) {
    }
}
