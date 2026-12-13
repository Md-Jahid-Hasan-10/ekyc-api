package com.ekyc.api.risk;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.client.ClientTenantScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * THE TENANT'S DROPDOWN OPTIONS — adding one, changing one, moving one, taking one off
 * offer.
 *
 * <p><strong>EVERY CHANGE CREATES A NEW MATRIX VERSION. IT NEVER EDITS ONE IN PLACE.</strong>
 * This is the rule the whole matrix already follows, and the option editor follows it for
 * the same reason: a case scored under version 1 must still say what it was scored under.
 * If an option's points were edited in place, every case that chose that option would
 * silently change its score — and the stored breakdown would no longer explain the stored
 * number.
 *
 * <p><strong>SO THE EDITOR READS THE CURRENT MATRIX, CHANGES THE OPTIONS IN IT, AND
 * WRITES IT BACK AS A NEW VERSION.</strong> The administrator's edit is a change to the
 * whole matrix, and it is audited the same way a whole-matrix change is: with the old
 * matrix rendered and the new one rendered, in the trail, synchronously, in the same
 * transaction.
 *
 * <p><strong>AN OPTION IS NEVER DELETED. IT IS DEACTIVATED.</strong> An option that a
 * customer has already chosen cannot be removed, because the case that chose it would
 * lose the answer it was scored on. So "remove this option" means "stop offering it", and
 * the row survives with its label, its points and its place in the list.
 */
@Service
public class RiskOptionService {

    private static final Logger log = LoggerFactory.getLogger(RiskOptionService.class);

    /** The code for a request that names a factor the customer does not answer. */
    public static final String NOT_A_CUSTOMER_FACTOR_CODE = "client.not_a_customer_risk_factor";

    /** The code for a request that names an option the factor does not have. */
    public static final String UNKNOWN_OPTION_CODE = "client.unknown_risk_option";

    /** The code for a request whose option label is already used in that factor. */
    public static final String DUPLICATE_LABEL_CODE = "client.duplicate_risk_option_label";

    /** The code for a request whose option points are out of range. */
    public static final String INVALID_POINTS_CODE = "client.invalid_risk_option_points";

    /** The code for a request that would leave the factor with no active option. */
    public static final String NO_ACTIVE_OPTION_CODE = "client.no_active_risk_option";

    /**
     * The largest an option may be worth.
     *
     * <p><strong>THE PLATFORM'S SCALE IS 0..100, AND THE PRODUCT'S SCALE IS 1..5.</strong>
     * The three customer-answered factors ship on the 1..5 scale — a higher number means
     * more risk — but the scale the CALCULATION uses is still 0..100, because the
     * derived factors are on it. So an option's points are accepted anywhere in 0..100,
     * and the console shows the 1..5 range as the guidance.
     */
    public static final double MAXIMUM_OPTION_POINTS = 100.0;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    private final RiskMatrixService matrixService;

    public RiskOptionService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            ClientAuditService auditService,
            RiskMatrixService matrixService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
        this.matrixService = matrixService;
    }

    /**
     * Adds an option to one of the tenant's customer-answered factors.
     *
     * @param clientId  the tenant
     * @param factorCode the factor
     * @param request   the option
     * @param actorId   who is adding it
     * @return the factor's options, in the new matrix version
     */
    public RiskOptionView add(UUID clientId, String factorCode, OptionRequest request,
            UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            requireCustomerFactor(factorCode);

            String code = requireCode(request);
            String label = requireLabel(request);
            double points = requirePoints(request);

            List<FactorState> factors = readFactors(clientId);

            FactorState factor = factors.stream()
                    .filter(candidate -> candidate.code.equals(factorCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no risk factor called " + factorCode + ".",
                            Map.of("factorCode", factorCode)));

            if (factor.options.stream().anyMatch(option -> option.code.equals(code))) {
                throw new ClientExceptions.Unprocessable(
                        UNKNOWN_OPTION_CODE,
                        "This factor already has an option called " + code + ".",
                        Map.of("factorCode", factorCode, "code", code));
            }

            requireUniqueLabel(factor, label, null);

            // THE NEW OPTION GOES AT THE END, UNLESS THE ADMINISTRATOR SAID WHERE.
            int position = request.position() == null
                    ? factor.nextPosition()
                    : request.position();

            factor.options.add(new OptionState(code, label, points, position, true));

            publish(clientId, factors, actorId);

            log.info("Tenant {} added the option {} to the factor {}", clientId, code,
                    factorCode);

            return view(clientId, factorCode);
        });
    }

    /**
     * Changes an option — its label, its points, its place in the list, or whether it is
     * still offered.
     *
     * @param clientId   the tenant
     * @param factorCode the factor
     * @param optionCode the option
     * @param request    the change
     * @param actorId    who is changing it
     * @return the factor's options, in the new matrix version
     */
    public RiskOptionView update(UUID clientId, String factorCode, String optionCode,
            OptionRequest request, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            requireCustomerFactor(factorCode);

            List<FactorState> factors = readFactors(clientId);

            FactorState factor = factors.stream()
                    .filter(candidate -> candidate.code.equals(factorCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no risk factor called " + factorCode + ".",
                            Map.of("factorCode", factorCode)));

            OptionState option = factor.options.stream()
                    .filter(candidate -> candidate.code.equals(optionCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no option called " + optionCode + " on this factor.",
                            Map.of("factorCode", factorCode, "code", optionCode)));

            String label = request.label() == null || request.label().isBlank()
                    ? option.label
                    : requireLabel(request);

            double points = request.points() == null ? option.points : requirePoints(request);

            requireUniqueLabel(factor, label, optionCode);

            boolean active = request.active() == null ? option.active : request.active();

            // DEACTIVATING THE LAST ACTIVE OPTION IS REFUSED.
            //
            // A factor whose every option is deactivated is a question the customer
            // cannot answer, and the customer would be shown an empty dropdown on a
            // REQUIRED field. So the refusal happens here, where the administrator can
            // see it — not later, at the customer's step.
            if (option.active && !active && factor.activeCount() <= 1) {
                throw new ClientExceptions.Unprocessable(
                        NO_ACTIVE_OPTION_CODE,
                        "This factor must keep at least one option active, or the "
                                + "customer is shown a dropdown with nothing in it.",
                        Map.of("factorCode", factorCode, "code", optionCode));
            }

            option.label = label;
            option.points = points;
            option.active = active;
            if (request.position() != null) {
                option.position = request.position();
            }

            publish(clientId, factors, actorId);

            log.info("Tenant {} changed the option {} of the factor {}", clientId, optionCode,
                    factorCode);

            return view(clientId, factorCode);
        });
    }

    /**
     * Takes an option off offer.
     *
     * <p><strong>THIS IS A DEACTIVATION, NOT A DELETION.</strong> The option may already
     * have been chosen by a customer, and a case that chose it must still be able to say
     * what it chose. So the row survives, with its label and its points; the customer is
     * simply not offered it any more.
     *
     * @param clientId   the tenant
     * @param factorCode the factor
     * @param optionCode the option
     * @param actorId    who is deactivating it
     * @return the factor's options, in the new matrix version
     */
    public RiskOptionView deactivate(UUID clientId, String factorCode, String optionCode,
            UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            requireCustomerFactor(factorCode);

            List<FactorState> factors = readFactors(clientId);

            FactorState factor = factors.stream()
                    .filter(candidate -> candidate.code.equals(factorCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no risk factor called " + factorCode + ".",
                            Map.of("factorCode", factorCode)));

            OptionState option = factor.options.stream()
                    .filter(candidate -> candidate.code.equals(optionCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no option called " + optionCode + " on this factor.",
                            Map.of("factorCode", factorCode, "code", optionCode)));

            if (option.active && factor.activeCount() <= 1) {
                throw new ClientExceptions.Unprocessable(
                        NO_ACTIVE_OPTION_CODE,
                        "This factor must keep at least one option active, or the "
                                + "customer is shown a dropdown with nothing in it.",
                        Map.of("factorCode", factorCode, "code", optionCode));
            }

            option.active = false;

            publish(clientId, factors, actorId);

            log.info("Tenant {} stopped offering the option {} of the factor {}", clientId,
                    optionCode, factorCode);

            return view(clientId, factorCode);
        });
    }

    /**
     * Moves an option to a new place in the list.
     *
     * <p><strong>THE POSITION IS THE ADMINISTRATOR'S OWN ORDERING, AND IT IS HONED
     * EXACTLY.</strong> The customer sees the options in this order, so moving one is a
     * change to what every customer of this bank is offered.
     *
     * @param clientId   the tenant
     * @param factorCode the factor
     * @param optionCode the option
     * @param position   where it goes
     * @param actorId    who is moving it
     * @return the factor's options, in the new matrix version
     */
    public RiskOptionView reorder(UUID clientId, String factorCode, String optionCode,
            int position, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            requireCustomerFactor(factorCode);

            if (position < 0) {
                throw new ClientExceptions.Unprocessable(
                        INVALID_POINTS_CODE,
                        "An option's position cannot be below 0.",
                        Map.of("position", position));
            }

            List<FactorState> factors = readFactors(clientId);

            FactorState factor = factors.stream()
                    .filter(candidate -> candidate.code.equals(factorCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no risk factor called " + factorCode + ".",
                            Map.of("factorCode", factorCode)));

            OptionState option = factor.options.stream()
                    .filter(candidate -> candidate.code.equals(optionCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no option called " + optionCode + " on this factor.",
                            Map.of("factorCode", factorCode, "code", optionCode)));

            option.position = position;

            publish(clientId, factors, actorId);

            log.info("Tenant {} moved the option {} of the factor {} to position {}",
                    clientId, optionCode, factorCode, position);

            return view(clientId, factorCode);
        });
    }

    // -----------------------------------------------------------------
    //  READING
    // -----------------------------------------------------------------

    /**
     * The tenant's options for one factor, as the console shows them.
     *
     * @param clientId   the tenant
     * @param factorCode the factor
     * @return the options
     */
    public RiskOptionView view(UUID clientId, String factorCode) {
        return tenantScope.inScope(clientId, () -> {
            requireCustomerFactor(factorCode);

            FactorState factor = readFactors(clientId).stream()
                    .filter(candidate -> candidate.code.equals(factorCode))
                    .findFirst()
                    .orElseThrow(() -> new ClientExceptions.Unprocessable(
                            UNKNOWN_OPTION_CODE,
                            "There is no risk factor called " + factorCode + ".",
                            Map.of("factorCode", factorCode)));

            List<RiskOptionView.Option> options = new ArrayList<>();
            for (OptionState option : factor.options) {
                // THE "NOT COLLECTED" ANSWER IS NOT AN OPTION THE ADMINISTRATOR MANAGES.
                //
                // It is the answer a factor falls back to when the question was not asked,
                // and it belongs to the CALCULATION, not to the dropdown. An administrator
                // who saw it in the list would try to rename it, reorder it and deactivate
                // it — and deactivating it is not merely useless, it is wrong: the factor's
                // missing points are what it is worth, and they live on the FACTOR.
                if (option.missing) {
                    continue;
                }

                options.add(new RiskOptionView.Option(
                        option.code, option.label, option.points, option.position,
                        option.active));
            }

            return new RiskOptionView(factor.code, factor.label, options);
        });
    }

    // -----------------------------------------------------------------
    //  WRITING
    // -----------------------------------------------------------------

    /**
     * Writes the edited factors as a NEW matrix version, and audits the change.
     *
     * <p><strong>THE WHOLE MATRIX IS REWRITTEN, BECAUSE A VERSION IS THE WHOLE MATRIX.</strong>
     * The factors that were not edited are copied over unchanged — their weights, their
     * points, their labels — and the edited one carries the administrator's change. The
     * version number goes up, and the old version's rows stay exactly as they were.
     *
     * <p><strong>AND THE AUDIT ROW IS WRITTEN IN THE SAME TRANSACTION.</strong> The trail
     * is a trail, not a log: it cannot disagree with the thing it describes.
     *
     * @param clientId the tenant
     * @param factors  the factors, edited
     * @param actorId  who is changing them
     */
    private void publish(UUID clientId, List<FactorState> factors, UUID actorId) {

        RiskMatrix before = matrixService.loadActive(clientId);

        int nextVersion = nextVersion(clientId);

        clientJdbcTemplate.update("""
                UPDATE client.tenant_risk_matrix_versions
                SET active = false, updated_at = now()
                WHERE client_id = ? AND active = TRUE
                """, clientId);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_matrix_versions
                    (client_id, version, active, source, engine_version)
                VALUES (?, ?, true, 'TENANT', ?)
                """, clientId, nextVersion, RiskCalculator.ENGINE_VERSION);

        for (FactorState factor : factors) {
            // THE POINTS SCALE IS COPIED, NOT RESET.
            //
            // A new version is the WHOLE matrix, so every factor is written again — and
            // a factor whose scale was left at the column's default would silently move
            // from the product's 1..5 onto the platform's 0..100. The calculation is a
            // weighted AVERAGE, so that change does not make the scores wrong in an
            // obvious way; it makes them wrong in the one way nobody notices: the three
            // customer-answered factors would contribute almost nothing to the score
            // while still carrying 65% of the weight.
            clientJdbcTemplate.update("""
                    INSERT INTO client.tenant_risk_factors
                        (client_id, matrix_version, factor_code, label, weight,
                         missing_points, position, points_scale)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    clientId, nextVersion, factor.code, factor.label, factor.weight,
                    factor.missingPoints, factor.position, (int) Math.round(factor.pointsScale));

            for (OptionState option : factor.options) {
                clientJdbcTemplate.update("""
                        INSERT INTO client.tenant_risk_factor_values
                            (client_id, matrix_version, factor_code, value_code,
                             label, points, is_missing, position, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        clientId, nextVersion, factor.code, option.code, option.label,
                        option.points, option.missing, option.position, option.active);
            }
        }

        // THE BANDS ARE COPIED UNCHANGED.
        //
        // The option editor edits OPTIONS. The bands belong to the matrix as a whole, and
        // a new version that lost them would be a matrix with nothing to grade a score
        // against.
        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_thresholds
                    (client_id, matrix_version, band, grade, minimum_score)
                SELECT client_id, ?, band, grade, minimum_score
                FROM client.tenant_risk_thresholds
                WHERE client_id = ? AND matrix_version = (
                        SELECT version FROM client.tenant_risk_matrix_versions
                        WHERE client_id = ? AND active = FALSE
                        ORDER BY version DESC LIMIT 1)
                """, nextVersion, clientId, clientId);

        RiskMatrix after = matrixService.loadActive(clientId);

        auditService.record(clientId,
                ClientAuditService.ChangeType.RISK_MATRIX_CHANGED,
                render(before),
                render(after),
                actorId);
    }

    /**
     * The next version number for this tenant.
     *
     * @param clientId the tenant
     * @return the version to create
     */
    private int nextVersion(UUID clientId) {
        Integer highest = clientJdbcTemplate.query("""
                SELECT MAX(version) AS version FROM client.tenant_risk_matrix_versions
                WHERE client_id = ?
                """, (resultSet, rowNum) -> resultSet.getInt("version"), clientId)
                .stream().findFirst().orElse(null);
        return highest == null ? 1 : highest + 1;
    }

    /**
     * The tenant's active matrix, as the option editor holds it.
     *
     * @param clientId the tenant
     * @return the factors, each with its options
     */
    private List<FactorState> readFactors(UUID clientId) {
        RiskMatrix matrix = matrixService.loadActive(clientId);

        List<FactorState> factors = new ArrayList<>();
        for (RiskFactorDefinition factor : matrix.factors()) {
            FactorState state = new FactorState(
                    factor.code(), factor.label(), factor.weight(),
                    factor.missingPoints(), factor.pointsScale(),
                    factorPosition(matrix, factor.code()));

            for (RiskFactorValue value : factor.values()) {
                state.options.add(new OptionState(
                        value.code(), value.label(), value.points(), value.position(),
                        value.active(), value.missing()));
            }

            factors.add(state);
        }
        return factors;
    }

    /**
     * The factor's place in the matrix.
     *
     * @param matrix the matrix
     * @param code   the factor's code
     * @return its position
     */
    private int factorPosition(RiskMatrix matrix, String code) {
        int position = 0;
        for (RiskFactorDefinition factor : matrix.factors()) {
            if (factor.code().equals(code)) {
                return position;
            }
            position++;
        }
        return position;
    }

    // -----------------------------------------------------------------
    //  VALIDATION
    // -----------------------------------------------------------------

    /**
     * Refuses a factor the customer does not answer.
     *
     * <p><strong>ONLY THE THREE CUSTOMER-ANSWERED FACTORS HAVE A DROPDOWN.</strong> The
     * account type, the branch and the NID status are observed by the platform, so there
     * is no list for a customer to pick from and nothing for an administrator to edit.
     *
     * @param factorCode the factor
     */
    private void requireCustomerFactor(String factorCode) {
        if (!RiskFactorCatalogue.isCustomerAnswered(factorCode)) {
            throw new ClientExceptions.Unprocessable(
                    NOT_A_CUSTOMER_FACTOR_CODE,
                    "Only the questions the customer answers have a list of options to "
                            + "manage: " + String.join(", ",
                            RiskFactorCatalogue.customerAnsweredFactors()) + ".",
                    Map.of("factorCode", factorCode));
        }
    }

    /**
     * The option's code.
     *
     * @param request the request
     * @return the code
     */
    private String requireCode(OptionRequest request) {
        if (request.code() == null || request.code().isBlank()) {
            throw new ClientExceptions.Unprocessable(
                    UNKNOWN_OPTION_CODE,
                    "An option must have a code.",
                    Map.of());
        }
        return request.code().trim();
    }

    /**
     * The option's label.
     *
     * @param request the request
     * @return the label
     */
    private String requireLabel(OptionRequest request) {
        if (request.label() == null || request.label().isBlank()) {
            throw new ClientExceptions.Unprocessable(
                    DUPLICATE_LABEL_CODE,
                    "An option must have a label.",
                    Map.of());
        }
        return request.label().trim();
    }

    /**
     * The option's points.
     *
     * @param request the request
     * @return the points
     */
    private double requirePoints(OptionRequest request) {
        if (request.points() == null) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_POINTS_CODE,
                    "An option must say what it is worth.",
                    Map.of());
        }
        double points = request.points();
        if (points < 0 || points > MAXIMUM_OPTION_POINTS) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_POINTS_CODE,
                    "An option's points must be between 0 and 100.",
                    Map.of("points", points));
        }
        return points;
    }

    /**
     * Refuses a label that another option of the same factor already uses.
     *
     * @param factor    the factor
     * @param label     the label
     * @param exceptCode the option being changed, which may keep its own label
     */
    private void requireUniqueLabel(FactorState factor, String label, String exceptCode) {
        String key = label.toLowerCase(Locale.ROOT);
        for (OptionState option : factor.options) {
            if (exceptCode != null && option.code.equals(exceptCode)) {
                continue;
            }
            if (option.label.toLowerCase(Locale.ROOT).equals(key)) {
                throw new ClientExceptions.Unprocessable(
                        DUPLICATE_LABEL_CODE,
                        "Two options of the same factor cannot carry the same label — a "
                                + "customer cannot tell them apart in a dropdown.",
                        Map.of("factorCode", factor.code, "label", label));
            }
        }
    }

    // -----------------------------------------------------------------
    //  RENDERING
    // -----------------------------------------------------------------

    /**
     * Renders a matrix for the audit trail.
     *
     * <p><strong>THE SAME RENDER THE MATRIX SERVICE USES.</strong> The trail must be
     * readable whether the change came from the matrix console or from the option editor,
     * so both render the same way.
     *
     * @param matrix the matrix
     * @return the rendered matrix
     */
    private String render(RiskMatrix matrix) {
        StringBuilder rendered = new StringBuilder();
        rendered.append("v").append(matrix.version()).append(";");
        for (RiskFactorDefinition factor : matrix.factors()) {
            rendered.append(factor.code()).append("@").append(factor.weight());
            rendered.append("/missing=").append(factor.missingPoints()).append("{");
            List<RiskFactorValue> values = new ArrayList<>(factor.values());
            values.sort((a, b) -> a.code().compareTo(b.code()));
            for (RiskFactorValue value : values) {
                rendered.append(value.code()).append("=").append(value.points());
                if (!value.active()) {
                    rendered.append("(off)");
                }
                rendered.append(",");
            }
            rendered.append("};");
        }
        rendered.append("bands:");
        for (RiskThreshold threshold : matrix.thresholds()) {
            rendered.append(threshold.grade()).append("@")
                    .append(threshold.minimumScore()).append(",");
        }
        return rendered.toString();
    }

    // -----------------------------------------------------------------
    //  THE HELD STATE
    // -----------------------------------------------------------------

    /**
     * ONE FACTOR, AS THE OPTION EDITOR HOLDS IT.
     */
    private static final class FactorState {
        private final String code;
        private final String label;
        private final double weight;
        private final double missingPoints;
        private final double pointsScale;
        private final int position;
        private final List<OptionState> options = new ArrayList<>();

        private FactorState(String code, String label, double weight, double missingPoints,
                double pointsScale, int position) {
            this.code = code;
            this.label = label;
            this.weight = weight;
            this.missingPoints = missingPoints;
            this.pointsScale = pointsScale;
            this.position = position;
        }

        /**
         * How many of this factor's options are still offered.
         *
         * <p><strong>THE "NOT COLLECTED" ANSWER IS NOT COUNTED.</strong> It is the
         * calculation's fallback, not a choice on offer: the customer is never shown it,
         * so it cannot be the last thing standing between the factor and an empty
         * dropdown. Counting it would let the administrator deactivate every answer a
         * customer could give — and the rule that exists to stop exactly that would never
         * fire.
         *
         * @return the count
         */
        private int activeCount() {
            int count = 0;
            for (OptionState option : options) {
                if (option.active && !option.missing) {
                    count++;
                }
            }
            return count;
        }

        /**
         * The place the next option goes.
         *
         * @return one past the last position
         */
        private int nextPosition() {
            int highest = -1;
            for (OptionState option : options) {
                if (option.position > highest) {
                    highest = option.position;
                }
            }
            return highest + 1;
        }
    }

    /**
     * ONE OPTION, AS THE OPTION EDITOR HOLDS IT.
     */
    private static final class OptionState {
        private final String code;
        private String label;
        private double points;
        private int position;
        private boolean active;
        private final boolean missing;

        private OptionState(String code, String label, double points, int position,
                boolean active, boolean missing) {
            this.code = code;
            this.label = label;
            this.points = points;
            this.position = position;
            this.active = active;
            this.missing = missing;
        }

        /**
         * A NEW option — one the administrator has just added, so it is not the "not
         * collected" row.
         *
         * @param code     the option's code
         * @param label    the option's label
         * @param points   what the option is worth
         * @param position where the option sits in the list
         * @param active   whether the option is offered
         */
        private OptionState(String code, String label, double points, int position,
                boolean active) {
            this(code, label, points, position, active, false);
        }
    }

    /**
     * WHAT THE ADMINISTRATOR SENDS WHEN THEY CHANGE AN OPTION.
     *
     * <p><strong>THE REQUEST NAMES NO TENANT AND NO FACTOR IN ITS BODY.</strong> The
     * tenant comes from the JWT's claim and the factor from the path. A body that could
     * name a tenant would let a caller change another bank's rules.
     *
     * <p><strong>AND EVERY FIELD IS OPTIONAL ON A CHANGE.</strong> An administrator
     * renaming an option sends the label and nothing else, and the points and the place
     * in the list stay as they were. So a field that is absent means "leave it alone",
     * which is not the same as "set it to nothing".
     *
     * @param code     the option's code
     * @param label    the option's label
     * @param points   what the option is worth
     * @param position where the option sits in the list
     * @param active   whether the option is still offered
     */
    public record OptionRequest(
            String code,
            String label,
            Double points,
            Integer position,
            Boolean active) {
    }
}
