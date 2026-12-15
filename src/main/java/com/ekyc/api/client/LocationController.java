package com.ekyc.api.client;

import com.ekyc.api.common.CorrelationIdHolder;
import com.ekyc.contracts.api.ApiResponse;
import java.util.List;
import org.springframework.http.ResponseEntity;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PathVariable;
import org.springframework.web.bind.annotation.RestController;

/**
 * Where a branch can be — the districts of Bangladesh and the thanas inside them.
 *
 * <p><strong>THIS IS REFERENCE DATA, AND IT IS THE SAME FOR EVERY TENANT.</strong> The
 * districts of a country do not belong to a bank, so neither list is scoped to one and
 * neither list changes when a bank changes. A district the customer picks is a district
 * of the country; which of its thanas the bank has a branch in is the bank's own business,
 * and that is answered by the bank's branch list, not by this one.
 *
 * <p><strong>THE TWO ROUTES ARE THE SAME DATA FOR THE TWO KINDS OF CALLER.</strong> The
 * tenant administrator needs the districts to place a branch, and the customer needs them
 * to choose one. The administrator carries a staff JWT and the customer carries a session
 * token, and the two credentials are not interchangeable — so the data is served on both
 * prefixes rather than on one of them, and each prefix keeps its own credential check.
 *
 * <p><strong>AND ONLY IDS AND NAMES COME BACK.</strong> A place is an identifier and a
 * name, and nothing else about it is needed to put it in a dropdown. The tenant does not
 * travel with the list, because the list is not the tenant's.
 */
@RestController
public class LocationController {

    private final LocationRepository repository;

    public LocationController(LocationRepository repository) {
        this.repository = repository;
    }

    /**
     * Every district of the country.
     *
     * @return the districts — an identifier and a name, in each language
     */
    @GetMapping({"/dashboard/v1/client/locations/districts",
            "/verify/v1/locations/districts"})
    public ResponseEntity<ApiResponse<List<LocationRepository.Location>>> listDistricts() {
        return ResponseEntity.ok(ApiResponse.success(
                repository.findDistricts(),
                CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The thanas of one district.
     *
     * <p><strong>A DISTRICT THAT DOES NOT EXIST IS A 404, NOT AN EMPTY LIST.</strong> The
     * empty list is a real answer — a district that exists but has no thanas read would
     * be indistinguishable from a district that does not exist. The two are different
     * facts and the caller has to be able to tell them apart: one means "pick another
     * district", the other means "you sent something that is not a district".
     *
     * @param districtCode the district's code
     * @return the district's thanas
     */
    @GetMapping({"/dashboard/v1/client/locations/districts/{districtCode}/thanas",
            "/verify/v1/locations/districts/{districtCode}/thanas"})
    public ResponseEntity<ApiResponse<List<LocationRepository.Location>>> listThanas(
            @PathVariable("districtCode") String districtCode) {

        if (!repository.districtExists(districtCode)) {
            throw new ClientExceptions.NotFound("There is no district with that code.");
        }

        return ResponseEntity.ok(ApiResponse.success(
                repository.findThanasOf(districtCode),
                CorrelationIdHolder.getOrCreate()));
    }
}
