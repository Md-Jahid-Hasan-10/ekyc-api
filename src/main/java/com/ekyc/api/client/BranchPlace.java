package com.ekyc.api.client;

import com.ekyc.api.client.model.Branch;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * The customer's bank, arranged by where it is.
 *
 * <p><strong>THE CUSTOMER IS NOT HANDED A FLAT LIST AND ASKED TO WORK OUT THE
 * GEOGRAPHY.</strong> They are asked three questions in order — which district, which
 * thana of that district, which branch — and this is the answer to all three, nested the
 * way the questions are asked. The client renders the first level, and the second and
 * third levels narrow as the customer chooses.
 *
 * <p><strong>AND THE NAMES ARE THE REFERENCE DATA'S NAMES.</strong> A branch carries the
 * CODES of its district and its thana — those are what the client sends back and what the
 * platform validates against — but a customer reads a NAME. So each level carries both:
 * the code to send and the name to read, in both languages, because a customer reads in
 * one of them.
 *
 * <p><strong>THE ORDER IS THE ORDER OF THE REFERENCE DATA.</strong> The districts come in
 * the order of the country's list and the thanas in the order of their district's list,
 * so the dropdown the customer scrolls is the same list every time and the same list the
 * administrator picks from.
 */
public final class BranchPlace {

    private BranchPlace() {
    }

    /**
     * Arranges a bank's branches into the cascade.
     *
     * <p><strong>THE ORDERING IS DONE HERE AND NOT IN THE DATABASE, BECAUSE THE DATABASE
     * SORTS BY CODE.</strong> The repository returns the branches in the order the
     * administrator's table shows them, which is by code. The customer's cascade is
     * ordered by geography, and the two orders are different — so the branches are
     * regrouped here, and the group's order follows the reference data's own order,
     * which is the order of the district names and the thana names.
     *
     * @param branches         the bank's placeable branches
     * @param locationRepository the reference data, for the names
     * @return the districts, each with its thanas, each with its branches
     */
    public static List<District> of(List<Branch> branches,
            LocationRepository locationRepository) {

        Map<String, List<Branch>> byDistrict = new LinkedHashMap<>();
        Map<String, Map<String, List<Branch>>> byThana = new LinkedHashMap<>();

        for (Branch branch : branches) {
            if (!branch.isPlaceable()) {
                // A BRANCH WITH NO THANa CANNOT BE PLACED, and the cascade offers the
                // branches of a thana — so it is not in the answer.
                continue;
            }

            String district = branch.districtCode();
            String thana = branch.thanaCode();

            byDistrict.computeIfAbsent(district, key -> new ArrayList<>()).add(branch);
            byThana.computeIfAbsent(district, key -> new LinkedHashMap<>())
                    .computeIfAbsent(thana, key -> new ArrayList<>())
                    .add(branch);
        }

        List<District> districts = new ArrayList<>();
        for (Map.Entry<String, List<Branch>> entry : byDistrict.entrySet()) {
            String districtCode = entry.getKey();

            List<Thana> thanas = new ArrayList<>();
            for (Map.Entry<String, List<Branch>> thanaEntry
                    : byThana.get(districtCode).entrySet()) {

                String thanaCode = thanaEntry.getKey();

                List<BranchChoice> choices = new ArrayList<>();
                for (Branch branch : thanaEntry.getValue()) {
                    choices.add(new BranchChoice(branch.code(), branch.name(),
                            branch.nameEn(), branch.address()));
                }

                thanas.add(new Thana(thanaCode,
                        locationRepository.nameOfThana(thanaCode),
                        locationRepository.nameOfThanaInBangla(thanaCode),
                        choices));
            }

            districts.add(new District(districtCode,
                    locationRepository.nameOfDistrict(districtCode),
                    locationRepository.nameOfDistrictInBangla(districtCode),
                    thanas));
        }

        return districts;
    }

    /**
     * One district, and the thanas of it.
     *
     * @param code   the district's code
     * @param name   the district's name, in English
     * @param nameBn the district's name, in Bangla
     * @param thanas the district's thanas
     */
    public record District(String code, String name, String nameBn, List<Thana> thanas) {
    }

    /**
     * One thana, and the branches of it.
     *
     * @param code     the thana's code
     * @param name     the thana's name, in English
     * @param nameBn   the thana's name, in Bangla
     * @param branches the bank's branches in this thana
     */
    public record Thana(String code, String name, String nameBn, List<BranchChoice> branches) {
    }

    /**
     * One branch, as the customer sees it.
     *
     * <p><strong>ONLY WHAT THE CUSTOMER READS.</strong> An identifier, a name, and the
     * address the customer may want to check they are going to the right place. No
     * status — every branch in here is open, and a branch that is not open is not in
     * here. No timestamps, no tenant: the list is already this bank's.
     *
     * @param id      the branch's code
     * @param name    the branch's name, in Bangla
     * @param nameEn  the branch's name in English, or null
     * @param address the branch's address, or null
     */
    public record BranchChoice(String id, String name, String nameEn, String address) {
    }
}
