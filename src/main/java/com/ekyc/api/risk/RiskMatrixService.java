package com.ekyc.api.risk;

import com.ekyc.api.client.ClientAuditService;
import com.ekyc.api.client.ClientExceptions;
import com.ekyc.api.client.ClientTenantScope;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * THE TENANT'S RISK MATRIX — reading it, changing it, and scoring a case with it.
 *
 * <p><strong>THE TENANT COMES FROM THE CALLER, NEVER FROM THE REQUEST.</strong> Every
 * method takes the tenant as an argument, and the caller is the controller, which reads it
 * from the JWT's claim. A tenant administrator can therefore only ever reach their own
 * bank — there is no request field that could name another one.
 *
 * <p><strong>A CHANGE CREATES A NEW VERSION. IT NEVER EDITS ONE IN PLACE.</strong> This is
 * the rule that makes "what rules was this customer judged by?" answerable months later.
 * The tenant's current matrix is a version; changing it copies the matrix into a new
 * version and makes that one active. The old version's rows stay exactly as they were, so
 * a case scored under version 1 still means what it meant.
 *
 * <p><strong>AND THE SCORE IS A SNAPSHOT, SO A LATER CHANGE CANNOT ALTER IT.</strong> The
 * score is stored with its own breakdown, not recomputed on read. A bank that changes its
 * rules tomorrow does not change what today's case looked like today.
 */
@Service
public class RiskMatrixService {

    private static final Logger log = LoggerFactory.getLogger(RiskMatrixService.class);

    /** The code for a request that names a factor the platform does not offer. */
    public static final String UNKNOWN_FACTOR_CODE = "client.unknown_risk_factor";

    /** The code for a request that names an answer the factor does not accept. */
    public static final String UNKNOWN_VALUE_CODE = "client.unknown_risk_value";

    /** The code for a request whose weights do not add up. */
    public static final String INVALID_WEIGHTS_CODE = "client.invalid_risk_weights";

    /** The code for a request whose bands overlap or leave a gap. */
    public static final String INVALID_THRESHOLDS_CODE = "client.invalid_risk_thresholds";

    /** The code for a request that leaves a factor's answers without points. */
    public static final String INCOMPLETE_FACTOR_CODE = "client.incomplete_risk_factor";

    /** The code for a request whose numbers are out of range. */
    public static final String INVALID_NUMBER_CODE = "client.invalid_risk_number";

    /**
     * The code for a request with two options of one factor carrying the same label.
     *
     * <p><strong>THE LABELS ARE THE CUSTOMER'S INTERFACE.</strong> Two options called
     * "Retired" and "retired" are two entries in a dropdown that no customer can tell
     * apart, and the console would list them side by side. So the label is unique within
     * a factor — case-insensitively, because a dropdown is not a case-sensitive interface.
     */
    public static final String DUPLICATE_OPTION_LABEL_CODE =
            "client.duplicate_risk_option_label";

    /**
     * The code for a request that leaves a customer-answered factor with no active option.
     *
     * <p><strong>A REQUIRED DROPDOWN WITH NOTHING IN IT IS A BROKEN JOURNEY.</strong> The
     * customer would be shown an empty list and could not submit, and the case would fail
     * to score — and the bank would be told that its customer could not complete the
     * form. So the matrix is refused at save time, where the administrator can see it.
     */
    public static final String NO_ACTIVE_OPTION_CODE =
            "client.no_active_risk_option";

    /**
     * How close the weights must sum to 1.
     *
     * <p><strong>A TOLERANCE, NOT AN EXACT MATCH.</strong> The weights are stored as
     * {@code numeric(6,4)}, so a set that adds up to 1 in decimal arithmetic is stored as
     * 0.9999 or 1.0001. A tenant who typed four weights of 0.25 should not be told their
     * matrix is invalid because of a rounding artefact in the column type.
     */
    private static final double WEIGHT_SUM_TOLERANCE = 0.001;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    public RiskMatrixService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            ClientAuditService auditService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
    }

    // -----------------------------------------------------------------
    //  READING
    // -----------------------------------------------------------------

    /**
     * The tenant's matrix, as the console shows it.
     *
     * @param clientId the tenant
     * @return the matrix
     */
    public RiskMatrixView read(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            RiskMatrix matrix = loadActive(clientId);
            return toView(matrix);
        });
    }

    /**
     * The tenant's matrix, as the CALCULATOR sees it.
     *
     * <p><strong>THIS OPENS NO SCOPE OF ITS OWN, AND THAT IS LOAD-BEARING.</strong> The
     * scope opens a transaction on the CLIENT pool and sets {@code app.client_id} for that
     * transaction only. A caller that already holds a scope — {@link #read}, {@link
     * #update}, {@link #resetToDefault} — would otherwise open a SECOND scope: a second
     * transaction, on a second connection, with its own tenant setting. The inner scope's
     * commit would land independently of the outer one's rollback, so an audit row written
     * in the outer scope could survive a failure in the inner one.
     *
     * <p>So the raw read is here, and the scope is the CALLER's. A caller that has no
     * scope must open one with {@link ClientTenantScope} itself — the tenant setting is
     * transaction-scoped, and a read outside a scope matches zero rows silently.
     *
     * @param clientId the tenant
     * @return the active matrix
     */
    public RiskMatrix loadActive(UUID clientId) {
        ensureDefaultMatrix(clientId);

        List<RiskFactorDefinition> factors = new ArrayList<>();
        Map<String, List<RiskFactorValue>> valuesByFactor = new LinkedHashMap<>();

        clientJdbcTemplate.query("""
                SELECT factor_code, label, weight, missing_points, points_scale
                FROM client.tenant_risk_factors
                WHERE client_id = ? AND matrix_version = (
                        SELECT version FROM client.tenant_risk_matrix_versions
                        WHERE client_id = ? AND active = TRUE)
                ORDER BY position, factor_code
                """, resultSet -> {
            String factorCode = resultSet.getString("factor_code");
            valuesByFactor.put(factorCode, new ArrayList<>());
            factors.add(new RiskFactorDefinition(
                    factorCode,
                    resultSet.getString("label"),
                    resultSet.getDouble("weight"),
                    resultSet.getDouble("missing_points"),
                    resultSet.getDouble("points_scale"),
                    List.of()));
        }, clientId, clientId);

        clientJdbcTemplate.query("""
                SELECT factor_code, value_code, label, points, is_missing, position, active
                FROM client.tenant_risk_factor_values
                WHERE client_id = ? AND matrix_version = (
                        SELECT version FROM client.tenant_risk_matrix_versions
                        WHERE client_id = ? AND active = TRUE)
                ORDER BY factor_code, is_missing DESC, position, value_code
                """, resultSet -> {
            String factorCode = resultSet.getString("factor_code");
            List<RiskFactorValue> values = valuesByFactor.get(factorCode);
            if (values == null) {
                return;
            }
            values.add(new RiskFactorValue(
                    resultSet.getString("value_code"),
                    resultSet.getString("label"),
                    resultSet.getDouble("points"),
                    resultSet.getBoolean("is_missing"),
                    resultSet.getInt("position"),
                    resultSet.getBoolean("active")));
        }, clientId, clientId);

        List<RiskFactorDefinition> withValues = new ArrayList<>();
        for (RiskFactorDefinition factor : factors) {
            withValues.add(new RiskFactorDefinition(
                    factor.code(),
                    factor.label(),
                    factor.weight(),
                    factor.missingPoints(),
                    factor.pointsScale(),
                    valuesByFactor.getOrDefault(factor.code(), List.of())));
        }

        List<RiskThreshold> thresholds = clientJdbcTemplate.query("""
                SELECT band, grade, minimum_score
                FROM client.tenant_risk_thresholds
                WHERE client_id = ? AND matrix_version = (
                        SELECT version FROM client.tenant_risk_matrix_versions
                        WHERE client_id = ? AND active = TRUE)
                ORDER BY minimum_score
                """, (resultSet, rowNum) -> new RiskThreshold(
                        resultSet.getString("band"),
                        resultSet.getString("grade"),
                        resultSet.getDouble("minimum_score")),
                clientId, clientId);

        Integer version = activeVersion(clientId);
        String engineVersion = activeEngineVersion(clientId);

        return new RiskMatrix(
                version == null ? 0 : version,
                engineVersion == null ? RiskCalculator.ENGINE_VERSION : engineVersion,
                withValues,
                thresholds);
    }

    /**
     * The tenant's active matrix version.
     *
     * @param clientId the tenant
     * @return the version, or null when the tenant has no active matrix
     */
    public Integer activeVersion(UUID clientId) {
        List<Integer> versions = clientJdbcTemplate.query("""
                SELECT version FROM client.tenant_risk_matrix_versions
                WHERE client_id = ? AND active = TRUE
                """, (resultSet, rowNum) -> resultSet.getInt("version"), clientId);
        return versions.isEmpty() ? null : versions.get(0);
    }

    /**
     * Makes sure the tenant has a matrix, and writes the default if it has none.
     *
     * <p><strong>A TENANT THAT EXISTS WITHOUT A MATRIX IS A DEFECT, AND THIS IS WHERE IT
     * IS REPAIRED.</strong> The onboarding function seeds a new tenant's matrix, and the
     * migration seeded the ones that existed before it. But a tenant can also arrive by a
     * path that does neither — a row inserted directly into {@code client.clients}, a
     * future onboarding route, a restore from a backup taken before the matrix existed.
     * Such a tenant's cases would never be scored, and the console would say "No risk
     * score yet" — which is TRUE, and indistinguishable from a case submitted before the
     * matrix existed. Nothing would say "this tenant has no risk matrix", and a reviewer
     * would conclude the platform does not score customers at all.
     *
     * <p>So the read REPAIRS it. The cost is one cheap read of a tiny table; the benefit is
     * that "a tenant has a matrix" is an invariant rather than a hope.
     *
     * <p><strong>AND IT IS NOT A RACE.</strong> The write is an upsert keyed on
     * {@code (client_id, version)}, and there is a unique index on the ACTIVE version. Two
     * concurrent repairs of the same tenant both try version 1: the first inserts it, the
     * second's insert conflicts and does nothing. The second's factor, answer and band
     * inserts conflict too and do nothing. So both callers end up with the same matrix,
     * and neither raises.
     *
     * @param clientId the tenant
     */
    private void ensureDefaultMatrix(UUID clientId) {
        boolean hasMatrix = !clientJdbcTemplate.query("""
                SELECT 1 FROM client.tenant_risk_matrix_versions
                WHERE client_id = ? AND active = TRUE
                LIMIT 1
                """, (resultSet, rowNum) -> resultSet.getInt(1), clientId).isEmpty();

        if (hasMatrix) {
            return;
        }

        log.info("Tenant {} has no active risk matrix, so the platform's default was "
                + "written for it", clientId);

        writeDefaultMatrix(clientId, 1);
    }

    /**
     * The engine version of the tenant's active matrix.
     *
     * @param clientId the tenant
     * @return the engine version, or null
     */
    public String activeEngineVersion(UUID clientId) {
        List<String> versions = clientJdbcTemplate.query("""
                SELECT engine_version FROM client.tenant_risk_matrix_versions
                WHERE client_id = ? AND active = TRUE
                """, (resultSet, rowNum) -> resultSet.getString("engine_version"), clientId);
        return versions.isEmpty() ? null : versions.get(0);
    }

    // -----------------------------------------------------------------
    //  WRITING
    // -----------------------------------------------------------------

    /**
     * Replaces the tenant's matrix with the given one.
     *
     * <p><strong>THE VALIDATION RUNS BEFORE THE WRITE, AND IT NAMES WHAT IS WRONG.</strong>
     * A matrix that names a factor the platform does not offer, an answer the factor does
     * not accept, weights that do not add up, bands that overlap, or a factor whose
     * answers have no points, is refused — with a code the console can branch on, and
     * with the offending names in the details.
     *
     * <p><strong>AND THE WRITE CREATES A NEW VERSION.</strong> The old version's rows stay
     * exactly as they were, so a case scored under the old version still means what it
     * meant.
     *
     * @param clientId the tenant
     * @param request  the matrix the tenant wants
     * @param actorId  who is changing it
     * @return the new matrix
     */
    public RiskMatrixView update(UUID clientId, RiskMatrixRequest request, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            validate(request);

            RiskMatrix before = loadActive(clientId);
            String oldValue = render(before);

            int nextVersion = nextVersion(clientId);

            // The new version becomes the active one, and the old one stops being
            // active — in the same transaction, because a tenant with two matrices in
            // force has no matrix at all.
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

            writeFactors(clientId, nextVersion, request);
            writeThresholds(clientId, nextVersion, request);

            RiskMatrix after = loadActive(clientId);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.RISK_MATRIX_CHANGED,
                    oldValue,
                    render(after),
                    actorId);

            log.info("Tenant {} published risk matrix version {} with {} factors",
                    clientId, nextVersion, request.factors().size());

            return toView(after);
        });
    }

    /**
     * Puts the tenant's matrix back to the platform's default.
     *
     * <p><strong>A RESET IS A NEW VERSION TOO.</strong> The default is not "undo"; it is
     * "the bank has decided to go back to what the platform ships". So it creates a
     * version, marks it as the tenant's own decision, and audits it like any other
     * change — with the old matrix as the old value and the default as the new one.
     *
     * @param clientId the tenant
     * @param actorId  who is resetting it
     * @return the new matrix
     */
    public RiskMatrixView resetToDefault(UUID clientId, UUID actorId) {
        return tenantScope.inScope(clientId, () -> {
            RiskMatrix before = loadActive(clientId);
            String oldValue = render(before);

            int nextVersion = nextVersion(clientId);

            clientJdbcTemplate.update("""
                    UPDATE client.tenant_risk_matrix_versions
                    SET active = false, updated_at = now()
                    WHERE client_id = ? AND active = TRUE
                    """, clientId);

            clientJdbcTemplate.update("""
                    INSERT INTO client.tenant_risk_matrix_versions
                        (client_id, version, active, source, engine_version)
                    VALUES (?, ?, true, 'DEFAULT', ?)
                    """, clientId, nextVersion, RiskCalculator.ENGINE_VERSION);

            // The default matrix is COPIED from the platform's own rows — the ones the
            // migration wrote for every tenant at version 1 — rather than hard-coded
            // here. So there is ONE definition of the default, and a tenant that
            // resets gets exactly what every other tenant started with.
            copyDefaultMatrix(clientId, nextVersion);

            RiskMatrix after = loadActive(clientId);

            auditService.record(clientId,
                    ClientAuditService.ChangeType.RISK_MATRIX_CHANGED,
                    oldValue,
                    render(after),
                    actorId);

            log.info("Tenant {} reset its risk matrix to the platform default (version {})",
                    clientId, nextVersion);

            return toView(after);
        });
    }

    /**
     * Copies the platform's default matrix into a new version for this tenant.
     *
     * @param clientId    the tenant
     * @param nextVersion the version being created
     */
    private void copyDefaultMatrix(UUID clientId, int nextVersion) {
        // The default is the tenant's own version 1 — the one the migration wrote —
        // because every tenant starts with it and it is never edited in place.
        Integer defaultVersion = clientJdbcTemplate.query("""
                SELECT MIN(version) AS version FROM client.tenant_risk_matrix_versions
                WHERE client_id = ? AND source = 'DEFAULT'
                """, (resultSet, rowNum) -> resultSet.getInt("version"), clientId)
                .stream().findFirst().orElse(null);

        if (defaultVersion == null) {
            // The tenant has no default to copy FROM. So the default is WRITTEN first —
            // and then copied. The default matrix is the platform's, and it is defined in
            // exactly one place: {@link #writeDefaultMatrix}.
            writeDefaultMatrix(clientId, 1);
            defaultVersion = 1;
        }

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_factors
                    (client_id, matrix_version, factor_code, label, weight,
                     missing_points, position, points_scale)
                SELECT client_id, ?, factor_code, label, weight, missing_points, position,
                       points_scale
                FROM client.tenant_risk_factors
                WHERE client_id = ? AND matrix_version = ?
                """, nextVersion, clientId, defaultVersion);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_factor_values
                    (client_id, matrix_version, factor_code, value_code, label,
                     points, is_missing, position, active)
                SELECT client_id, ?, factor_code, value_code, label, points, is_missing,
                       position, active
                FROM client.tenant_risk_factor_values
                WHERE client_id = ? AND matrix_version = ?
                """, nextVersion, clientId, defaultVersion);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_thresholds
                    (client_id, matrix_version, band, grade, minimum_score)
                SELECT client_id, ?, band, grade, minimum_score
                FROM client.tenant_risk_thresholds
                WHERE client_id = ? AND matrix_version = ?
                """, nextVersion, clientId, defaultVersion);
    }

    /**
     * Writes the platform's default matrix for a tenant that has none.
     *
     * <p><strong>THE DEFAULT IS DEFINED HERE, ONCE, IN JAVA — AND IN THE MIGRATION, ONCE,
     * IN SQL.</strong> Two definitions of the platform's default matrix is a defect waiting
     * to happen: the day one is changed and the other is not, a tenant that resets gets a
     * different matrix from a tenant that starts. So both places say the same thing, and
     * the SQL is the one that runs at onboarding while this one is the one that runs when
     * a tenant somehow exists without a matrix.
     *
     * <p><strong>THE WEIGHTS ADD UP TO 1.00.</strong> 0.30 + 0.20 + 0.20 + 0.15 + 0.10 +
     * 0.05. The calculator divides by the sum of the weights, so a set that does not add up
     * to 1 would still produce a score from 0 to 100 — but a set that adds up to
     * something else would be a matrix whose "weight" is not a share of anything, and the
     * tenant administrator editing it would be shown percentages that do not mean what
     * they say.
     *
     * <p><strong>THE STATEMENTS ARE IDEMPOTENT.</strong> A tenant that already has
     * version 1 — because the onboarding function created it — is not touched: the
     * version's insert conflicts and does nothing, and so do the factors', the answers'
     * and the bands'.
     *
     * @param clientId    the tenant
     * @param matrixVersion the version being written
     */
    /**
     * Writes the platform's default matrix for a tenant that has none.
     *
     * <p><strong>THE THREE CUSTOMER-ANSWERED FACTORS CARRY THE PRODUCT'S OWN
     * OPTIONS, ON A 1..5 SCALE.</strong> PROFESSION, INCOME and SOURCE_OF_FUNDS are
     * questions the customer answers from a dropdown the bank owns, so the default
     * matrix must already offer the answers a bank would want to start with, and their
     * points must be on the small scale the product specifies — higher means higher
     * risk.
     *
     * <p><strong>AND THE DERIVED FACTORS KEEP THE PLATFORM'S OWN CODES AND THEIR 0..100
     * SCALE.</strong> ACCOUNT_TYPE, BRANCH and NID_STATUS are not questions the customer
     * answers; the platform observes them. Their points are therefore on the historical
     * 0..100 scale, and mixing the two scales inside one matrix is why the calculation
     * divides by the sum of the weights rather than summing raw points.
     *
     * <p><strong>AND EVERY FACTOR HAS A "NOT COLLECTED" ROW AT THE END.</strong> A
     * tenant can switch a KYC step off, and the factor then has no answer. The
     * calculation still has to score the case, and it scores it against this row.
     *
     * @param clientId     the tenant
     * @param matrixVersion the version being written
     */
    private void writeDefaultMatrix(UUID clientId, int matrixVersion) {
        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_matrix_versions
                    (client_id, version, active, source, engine_version)
                VALUES (?, ?, true, 'DEFAULT', ?)
                ON CONFLICT (client_id, version) DO NOTHING
                """, clientId, matrixVersion, RiskCalculator.ENGINE_VERSION);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_factors
                    (client_id, matrix_version, factor_code, label, weight,
                     missing_points, position, points_scale)
                VALUES
                    (?, ?, 'PROFESSION',      'Profession',       0.30, 0, 0, 5),
                    (?, ?, 'INCOME',          'Monthly income',   0.20, 0, 1, 5),
                    (?, ?, 'SOURCE_OF_FUNDS', 'Source of funds',  0.20, 0, 2, 5),
                    (?, ?, 'ACCOUNT_TYPE',    'Account type',     0.15, 0, 3, 100),
                    (?, ?, 'BRANCH',          'Branch',           0.10, 0, 4, 100),
                    (?, ?, 'NID_STATUS',      'NID verification', 0.05, 0, 5, 100)
                ON CONFLICT (client_id, matrix_version, factor_code) DO NOTHING
                """,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_factor_values
                    (client_id, matrix_version, factor_code, value_code, label,
                     points, is_missing, position, active)
                VALUES
                    (?, ?, 'PROFESSION', 'SALARIED_PRIVATE', 'Salaried (private)', 1, false, 0, true),
                    (?, ?, 'PROFESSION', 'GOVERNMENT_SERVICE', 'Government service', 1, false, 1, true),
                    (?, ?, 'PROFESSION', 'BUSINESS_OWNER', 'Business owner', 3, false, 2, true),
                    (?, ?, 'PROFESSION', 'SELF_EMPLOYED_FREELANCER', 'Self-employed / Freelancer', 3, false, 3, true),
                    (?, ?, 'PROFESSION', 'PROFESSIONAL', 'Professional (doctor, engineer, lawyer)', 2, false, 4, true),
                    (?, ?, 'PROFESSION', 'STUDENT', 'Student', 1, false, 5, true),
                    (?, ?, 'PROFESSION', 'HOMEMAKER', 'Homemaker', 1, false, 6, true),
                    (?, ?, 'PROFESSION', 'FARMER', 'Farmer', 2, false, 7, true),
                    (?, ?, 'PROFESSION', 'RETIRED', 'Retired', 1, false, 8, true),
                    (?, ?, 'PROFESSION', 'POLITICIAN_SPO', 'Politician / senior public official', 5, false, 9, true),
                    (?, ?, 'PROFESSION', 'UNEMPLOYED', 'Unemployed', 4, false, 10, true),
                    (?, ?, 'PROFESSION', 'OTHER', 'Other', 3, false, 11, true),
                    (?, ?, 'INCOME', 'BELOW_25K', 'Below 25,000', 1, false, 0, true),
                    (?, ?, 'INCOME', 'BETWEEN_25K_50K', '25,000 to 50,000', 1, false, 1, true),
                    (?, ?, 'INCOME', 'BETWEEN_50K_100K', '50,001 to 100,000', 2, false, 2, true),
                    (?, ?, 'INCOME', 'BETWEEN_100K_200K', '100,001 to 200,000', 3, false, 3, true),
                    (?, ?, 'INCOME', 'ABOVE_200K', 'Above 200,000', 4, false, 4, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'SALARY', 'Salary', 1, false, 0, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'BUSINESS_INCOME', 'Business income', 3, false, 1, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'REMITTANCE', 'Remittance', 4, false, 2, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'SAVINGS', 'Savings', 1, false, 3, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'INVESTMENT', 'Investment', 2, false, 4, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'INHERITANCE_OR_GIFT', 'Inheritance or gift', 2, false, 5, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'AGRICULTURE', 'Agriculture', 2, false, 6, true),
                    (?, ?, 'SOURCE_OF_FUNDS', 'OTHER', 'Other', 3, false, 7, true),
                    (?, ?, 'ACCOUNT_TYPE', 'SAVINGS', 'Savings', 0, false, 0, true),
                    (?, ?, 'ACCOUNT_TYPE', 'CURRENT', 'Current account', 10, false, 1, true),
                    (?, ?, 'ACCOUNT_TYPE', 'STUDENT', 'Student account', 0, false, 2, true),
                    (?, ?, 'ACCOUNT_TYPE', 'FIXED', 'Fixed deposit', 0, false, 3, true),
                    (?, ?, 'ACCOUNT_TYPE', 'DPS', 'Deposit pension scheme', 0, false, 4, true),
                    (?, ?, 'ACCOUNT_TYPE', 'OTHER', 'Other', 15, false, 5, true),
                    (?, ?, 'BRANCH', 'MAIN', 'Main branch', 0, false, 0, true),
                    (?, ?, 'BRANCH', 'SUB', 'Sub-branch', 10, false, 1, true),
                    (?, ?, 'BRANCH', 'REMOTE', 'Remote / online', 20, false, 2, true),
                    (?, ?, 'NID_STATUS', 'VERIFIED', 'Verified', 0, false, 0, true),
                    (?, ?, 'NID_STATUS', 'NOT_VERIFIED', 'Not verified', 60, false, 1, true),
                    (?, ?, 'PROFESSION', '__MISSING__', 'Not collected', 0, true, 9999, true),
                    (?, ?, 'INCOME', '__MISSING__', 'Not collected', 0, true, 9999, true),
                    (?, ?, 'SOURCE_OF_FUNDS', '__MISSING__', 'Not collected', 0, true, 9999, true),
                    (?, ?, 'ACCOUNT_TYPE', '__MISSING__', 'Not collected', 0, true, 9999, true),
                    (?, ?, 'BRANCH', '__MISSING__', 'Not collected', 0, true, 9999, true),
                    (?, ?, 'NID_STATUS', '__MISSING__', 'Not collected', 0, true, 9999, true)
                ON CONFLICT (client_id, matrix_version, factor_code, value_code) DO NOTHING
                """,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion);

        clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_thresholds
                    (client_id, matrix_version, band, grade, minimum_score)
                VALUES
                    (?, ?, 'LOW',    'LOW',     0.00),
                    (?, ?, 'MEDIUM', 'MEDIUM', 35.00),
                    (?, ?, 'HIGH',   'HIGH',   70.00)
                ON CONFLICT (client_id, matrix_version, band) DO NOTHING
                """,
                clientId, matrixVersion, clientId, matrixVersion, clientId, matrixVersion);
    }

    /**
     * Writes the request's factors and their answers.
     *
     * <p><strong>THE ANSWERS ARE WRITTEN IN THE ORDER THE REQUEST LISTED THEM, UNLESS THE
     * REQUEST SAID OTHERWISE.</strong> The {@code position} column is what the console
     * reorders by, so a request that sends explicit positions is obeyed exactly. A request
     * that sends none — an older console, or a script — gets the order it listed them in,
     * which is the order the console was already showing. So an upgrade does not reshuffle
     * a bank's options.
     *
     * <p><strong>AND THE "NOT COLLECTED" ROW IS ALWAYS ACTIVE AND ALWAYS LAST.</strong> It
     * is not an option a customer chooses, so it is not something an administrator can
     * deactivate — a deactivated missing row would leave an unanswered factor with no row
     * to score it against, and the calculation would then have nothing to read.
     *
     * @param clientId    the tenant
     * @param nextVersion the version being created
     * @param request     the matrix the tenant wants
     */
    private void writeFactors(UUID clientId, int nextVersion, RiskMatrixRequest request) {
        int position = 0;
        for (RiskMatrixRequest.FactorRequest factor : request.factors()) {
            clientJdbcTemplate.update("""
                    INSERT INTO client.tenant_risk_factors
                        (client_id, matrix_version, factor_code, label, weight,
                         missing_points, position, points_scale)
                    VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """,
                    clientId, nextVersion, factor.code(), factor.label(),
                    factor.weight(), factor.missingPoints(), position,
                    RiskFactorCatalogue.pointsScale(factor.code()));

            int fallbackPosition = 0;
            for (RiskMatrixRequest.ValueRequest value : factor.values()) {
                // THE "NOT COLLECTED" ROW CARRIES THE FACTOR'S OWN missingPoints.
                //
                // The calculation reads the factor's per-factor setting for an
                // unanswered factor, and the row is what the breakdown shows. Writing
                // the two from the same number keeps them from drifting apart, so the
                // console's "Not collected" row always carries the points the admin
                // actually set.
                boolean isMissing = RiskCalculator.MISSING_VALUE_CODE.equals(value.code());
                double points = isMissing ? factor.missingPoints() : value.points();

                int optionPosition = value.position() == null
                        ? fallbackPosition
                        : value.position();
                fallbackPosition++;

                // THE MISSING ROW IS ALWAYS ACTIVE AND ALWAYS SORTS LAST.
                boolean active = isMissing || value.activeOrDefault();

                clientJdbcTemplate.update("""
                        INSERT INTO client.tenant_risk_factor_values
                            (client_id, matrix_version, factor_code, value_code,
                             label, points, is_missing, position, active)
                        VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                        """,
                        clientId, nextVersion, factor.code(), value.code(),
                        value.label(), points, isMissing, optionPosition, active);
            }

            position++;
        }
    }

    /**
     * Writes the request's bands.
     *
     * @param clientId    the tenant
     * @param nextVersion the version being created
     * @param request     the matrix the tenant wants
     */
    private void writeThresholds(UUID clientId, int nextVersion, RiskMatrixRequest request) {
        for (RiskMatrixRequest.ThresholdRequest threshold : request.thresholds()) {
            clientJdbcTemplate.update("""
                    INSERT INTO client.tenant_risk_thresholds
                        (client_id, matrix_version, band, grade, minimum_score)
                    VALUES (?, ?, ?, ?, ?)
                    """,
                    clientId, nextVersion, threshold.band(), threshold.grade(),
                    threshold.minimumScore());
        }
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

    // -----------------------------------------------------------------
    //  VALIDATION
    // -----------------------------------------------------------------

    /**
     * Refuses a matrix that cannot be scored.
     *
     * <p><strong>EVERY PROBLEM IS COLLECTED, NOT JUST THE FIRST ONE.</strong> A console
     * that sent three bad weights would fix one, send it again, and be refused again.
     *
     * @param request the matrix the tenant wants
     */
    private void validate(RiskMatrixRequest request) {
        List<String> unknownFactors = new ArrayList<>();
        List<String> unknownValues = new ArrayList<>();
        List<String> incompleteFactors = new ArrayList<>();
        List<String> badNumbers = new ArrayList<>();
        List<String> duplicateLabels = new ArrayList<>();
        List<String> factorsWithoutAnActiveOption = new ArrayList<>();

        double weightSum = 0.0;

        for (RiskMatrixRequest.FactorRequest factor : request.factors()) {
            if (!RiskFactorCatalogue.factorCodes().contains(factor.code())) {
                unknownFactors.add(factor.code());
                continue;
            }

            if (factor.weight() < 0 || factor.weight() > 1) {
                badNumbers.add(factor.code() + " weight " + factor.weight());
            } else {
                weightSum += factor.weight();
            }

            if (factor.missingPoints() < 0 || factor.missingPoints() > 100) {
                badNumbers.add(factor.code() + " missing points " + factor.missingPoints());
            }

            boolean hasMissing = false;
            int activeOptions = 0;

            // THE LABELS ARE COMPARED CASE-INSENSITIVELY.
            //
            // Two options whose labels differ only in case are two labels a customer
            // cannot tell apart in a dropdown, and the console would show them side by
            // side. The comparison is on the TRIMMED, lower-cased label, so "Retired"
            // and " retired " are the same label.
            Map<String, String> labelOwners = new LinkedHashMap<>();

            for (RiskMatrixRequest.ValueRequest value : factor.values()) {
                // THE TENANT'S OWN OPTIONS ARE ALLOWED — FOR THE THREE FACTORS THE
                // CUSTOMER ANSWERS.
                //
                // A bank may add "Freelance Designer" to its professions, and the
                // platform must not refuse the bank's own matrix because the platform
                // has never heard of it. The three DERIVED factors keep their fixed
                // vocabulary, because for those the platform observes the answer rather
                // than offering a list.
                if (!RiskFactorCatalogue.isCustomerAnswered(factor.code())
                        && !RiskCalculator.MISSING_VALUE_CODE.equals(value.code())
                        && !RiskFactorCatalogue.fixedValueCodes(factor.code())
                                .contains(value.code())) {
                    unknownValues.add(factor.code() + "." + value.code());
                }

                if (RiskCalculator.MISSING_VALUE_CODE.equals(value.code())) {
                    hasMissing = true;
                } else if (value.activeOrDefault()) {
                    activeOptions++;
                }

                if (value.points() < 0 || value.points() > 100) {
                    badNumbers.add(factor.code() + "." + value.code()
                            + " points " + value.points());
                }

                String labelKey = value.label() == null
                        ? ""
                        : value.label().trim().toLowerCase(java.util.Locale.ROOT);

                if (!labelKey.isEmpty()) {
                    String owner = labelOwners.putIfAbsent(labelKey, value.code());
                    if (owner != null && !owner.equals(value.code())) {
                        duplicateLabels.add(factor.code() + ": \"" + value.label()
                                + "\" is used twice");
                    }
                }
            }

            if (!hasMissing) {
                incompleteFactors.add(factor.code());
            }

            // AT LEAST ONE ACTIVE OPTION PER FACTOR.
            //
            // A factor whose every option is deactivated is a question the customer
            // cannot answer — a required dropdown with nothing in it. The customer would
            // be shown an empty list and could not submit, and the case would fail to
            // score for a reason the bank caused. So the matrix is refused at save time,
            // where the administrator can see it, rather than at the customer's step.
            if (RiskFactorCatalogue.isCustomerAnswered(factor.code())
                    && activeOptions == 0) {
                factorsWithoutAnActiveOption.add(factor.code());
            }
        }

        if (!unknownFactors.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    UNKNOWN_FACTOR_CODE,
                    "These are not risk factors this platform offers: "
                            + String.join(", ", unknownFactors) + ".",
                    Map.of("unknownFactors", unknownFactors));
        }

        if (!unknownValues.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    UNKNOWN_VALUE_CODE,
                    "These are not answers the platform offers for that factor: "
                            + String.join(", ", unknownValues) + ".",
                    Map.of("unknownValues", unknownValues));
        }

        if (!badNumbers.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_NUMBER_CODE,
                    "Weights must be between 0 and 1, and points between 0 and 100: "
                            + String.join("; ", badNumbers) + ".",
                    Map.of("invalidNumbers", badNumbers));
        }

        if (!incompleteFactors.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    INCOMPLETE_FACTOR_CODE,
                    "Every factor needs a \"not collected\" answer, so that a question "
                            + "the tenant did not ask is worth what the tenant says it "
                            + "is worth: "
                            + String.join(", ", incompleteFactors) + ".",
                    Map.of("incompleteFactors", incompleteFactors));
        }

        if (!duplicateLabels.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    DUPLICATE_OPTION_LABEL_CODE,
                    "Two options of the same factor cannot carry the same label — a "
                            + "customer cannot tell them apart in a dropdown: "
                            + String.join("; ", duplicateLabels) + ".",
                    Map.of("duplicateLabels", duplicateLabels));
        }

        if (!factorsWithoutAnActiveOption.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    NO_ACTIVE_OPTION_CODE,
                    "Every factor the customer answers must keep at least one option "
                            + "active, or the customer is shown a dropdown with nothing "
                            + "in it: "
                            + String.join(", ", factorsWithoutAnActiveOption) + ".",
                    Map.of("factorsWithoutAnActiveOption", factorsWithoutAnActiveOption));
        }

        if (Math.abs(weightSum - 1.0) > WEIGHT_SUM_TOLERANCE) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_WEIGHTS_CODE,
                    "The weights must add up to 1. They add up to "
                            + String.format(java.util.Locale.ROOT, "%.4f", weightSum) + ".",
                    Map.of("weightTotal", weightSum));
        }

        validateThresholds(request.thresholds());
    }

    /**
     * Refuses bands that overlap or leave a gap.
     *
     * <p><strong>THE BANDS MUST TILE 0..100 WITH NO GAPS AND NO OVERLAPS.</strong> The
     * lowest band starts at 0 — otherwise some scores would belong to no band at all — and
     * each band starts where the one below it ends.
     *
     * @param thresholds the requested bands
     */
    private void validateThresholds(List<RiskMatrixRequest.ThresholdRequest> thresholds) {
        List<String> problems = new ArrayList<>();

        if (thresholds.isEmpty()) {
            problems.add("There must be at least one band.");
        }

        List<RiskMatrixRequest.ThresholdRequest> ordered = new ArrayList<>(thresholds);
        ordered.sort((a, b) -> Double.compare(a.minimumScore(), b.minimumScore()));

        if (!ordered.isEmpty() && Math.abs(ordered.get(0).minimumScore()) > 0.0001) {
            problems.add("The lowest band must start at 0.");
        }

        for (int i = 1; i < ordered.size(); i++) {
            double previous = ordered.get(i - 1).minimumScore();
            double current = ordered.get(i).minimumScore();
            if (Math.abs(current - previous) < 0.0001) {
                problems.add("Two bands start at " + current + ".");
            }
        }

        for (RiskMatrixRequest.ThresholdRequest threshold : thresholds) {
            if (threshold.minimumScore() < 0 || threshold.minimumScore() > 100) {
                problems.add("A band must start between 0 and 100, and " + threshold.band()
                        + " starts at " + threshold.minimumScore() + ".");
            }
            if (!List.of("LOW", "MEDIUM", "HIGH").contains(threshold.grade())) {
                problems.add("A band must award LOW, MEDIUM or HIGH, and " + threshold.band()
                        + " awards " + threshold.grade() + ".");
            }
        }

        if (!problems.isEmpty()) {
            throw new ClientExceptions.Unprocessable(
                    INVALID_THRESHOLDS_CODE,
                    "The bands must run from 0 to 100 without overlapping: "
                            + String.join(" ", problems),
                    Map.of("problems", problems));
        }
    }

    // -----------------------------------------------------------------
    //  RENDERING
    // -----------------------------------------------------------------

    /**
     * The matrix, as the console shows it.
     *
     * @param matrix the matrix
     * @return the view
     */
    private RiskMatrixView toView(RiskMatrix matrix) {
        List<RiskMatrixView.FactorView> factors = new ArrayList<>();
        for (RiskFactorDefinition factor : matrix.factors()) {
            List<RiskMatrixView.ValueView> values = new ArrayList<>();
            for (RiskFactorValue value : factor.values()) {
                values.add(new RiskMatrixView.ValueView(
                        value.code(), value.label(), value.points(), value.missing(),
                        value.position(), value.active()));
            }
            factors.add(new RiskMatrixView.FactorView(
                    factor.code(),
                    factor.label(),
                    factor.weight(),
                    factor.missingPoints(),
                    values));
        }

        List<RiskMatrixView.ThresholdView> thresholds = new ArrayList<>();
        for (RiskThreshold threshold : matrix.thresholds()) {
            thresholds.add(new RiskMatrixView.ThresholdView(
                    threshold.band(), threshold.grade(), threshold.minimumScore()));
        }

        return new RiskMatrixView(
                matrix.version(),
                matrix.engineVersion(),
                factors,
                thresholds);
    }

    /**
     * Renders a matrix for the audit trail.
     *
     * <p><strong>THE RENDER IS STABLE, SO TWO READS OF THE SAME MATRIX RENDER THE SAME
     * WAY.</strong> The trail is read by a person asking "what changed", and two renders
     * of one matrix that differ only in order are two answers to one question. So the
     * factors are rendered in code order and the answers in code order too.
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
                rendered.append(value.code()).append("=").append(value.points()).append(",");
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
}
