package com.ekyc.api.risk;

import com.ekyc.api.client.ClientTenantScope;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * SCORES A CASE, AND STORES THE ANSWER.
 *
 * <p><strong>THE SCORE IS A SNAPSHOT, NOT A READING.</strong> It is written with its own
 * breakdown and its own matrix version, and it is never recomputed on read. A bank that
 * changes its rules tomorrow does not change what today's case looked like today — and a
 * reviewer looking at a case from six months ago sees the rules that produced it.
 *
 * <p><strong>THE SNAPSHOT LIVES IN THE {@code client} SCHEMA, AND THIS SERVICE READS AND
 * WRITES IT ON THE CLIENT POOL.</strong> The API owns the {@code client} schema, and the
 * risk matrix lives there too — so the score and the rules that produced it sit side by
 * side, and a tenant administrator's matrix change and the cases scored under it are one
 * story rather than two.
 *
 * <p><strong>AND THE PROJECTION ONTO THE CASE IS NOT THIS SERVICE'S JOB.</strong> The
 * case lives in {@code workflow}, and the API's {@code client} role holds NO grant on the
 * {@code workflow} schema at all — a query from the client pool against
 * {@code workflow.kyc_applications} fails with "permission denied for table", and a
 * write would fail with the same. The case's two columns are therefore written by the
 * workflow module, which owns that table, as part of the case's own INSERT — see
 * {@code WorkflowRepository.insertApplication}. The score and the projection are written
 * by two modules in two transactions, and they are reconciled by the score's own
 * primary key rather than by a lock.
 *
 * <p><strong>NO PERSONAL DATA IS LOGGED, AND NONE IS STORED IN THE SNAPSHOT.</strong> The
 * breakdown holds the factor's CODE, the answer's LABEL, the points, the weight and the
 * subtotal — the answer's label is the platform's own wording ("Remittance"), not the
 * customer's own words, and no NID, no phone number and no income figure is written
 * anywhere. A risk log that carried a customer's income would be a second copy of the
 * customer's personal data in a place nobody thought to mask it.
 */
@Service
public class RiskScoringService {

    private static final Logger log = LoggerFactory.getLogger(RiskScoringService.class);

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final RiskMatrixService matrixService;

    private final RiskAnswerExtractor answerExtractor;

    private final ObjectMapper objectMapper;

    public RiskScoringService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            RiskMatrixService matrixService,
            ObjectMapper objectMapper) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.matrixService = matrixService;
        this.answerExtractor = new RiskAnswerExtractor(objectMapper);
        this.objectMapper = objectMapper;
    }

    /**
     * The customer's KYC facts, as the risk engine sees them.
     *
     * <p><strong>THE FACTS ARE A PARAMETER, NOT A READ.</strong> They are the customer's
     * own step results, copied onto the case at submission. The API's {@code client} role
     * holds NO grant on the {@code workflow} schema, so this service cannot read them
     * back from the case — and it does not need to: the submit path already holds them,
     * and reading them a second time would mean reading them from a table this module
     * may not touch.
     *
     * @param customerInformation the CUSTOMER_INFORMATION step's result, as JSON
     * @param accountType         the ACCOUNT_TYPE step's result, as JSON
     * @param nidResult           the NID_VERIFICATION step's result, as JSON
     * @param branchCode          the branch the customer chose, or null
     */
    public record CustomerFacts(
            String customerInformation,
            String accountType,
            String nidResult,
            String branchCode) {
    }

    /**
     * Scores a case from the facts the customer gave.
     *
     * <p><strong>THE SCORE IS COMPUTED FROM THE FACTS THE CUSTOMER GAVE, AND FROM
     * NOTHING ELSE.</strong> A score that read anything else — a later edit, a tenant's
     * current matrix — would not be the score the case was judged by.
     *
     * <p><strong>AND A TENANT WITH NO MATRIX GETS NO SCORE, WHICH IS NOT A FAILURE.</strong>
     * A tenant that has said "I do not score my customers" gets no score, and the case
     * says "no risk score yet" in the console — which is TRUE.
     *
     * <p><strong>THE EVALUATION IS SEPARATE FROM THE WRITE, BECAUSE THE CASE DOES NOT
     * EXIST YET WHEN THE SCORE IS COMPUTED.</strong> The score is computed BEFORE the
     * submission, so that the case's own columns can carry it — the case is created with
     * its score, rather than created without one and patched afterwards. The snapshot is
     * written after, once the case has an identifier to key it on.
     *
     * @param clientId the tenant
     * @param facts    the customer's KYC facts
     * @return the evaluation, or null when the tenant has no matrix to score with
     */
    public RiskEvaluation evaluate(UUID clientId, CustomerFacts facts) {
        return tenantScope.inScope(clientId, () -> {
            RiskMatrix matrix = matrixService.loadActive(clientId);

            if (matrix.thresholds().isEmpty()) {
                // A tenant with no matrix has said "I do not score my customers". The
                // honest answer is no score at all, and the case says "no risk score
                // yet" in the console — which is TRUE, and not a failure.
                log.info("Tenant {} has no active risk matrix, so its cases are not "
                        + "scored", clientId);
                return null;
            }

            Map<String, String> answers = answerExtractor.extract(
                    facts.customerInformation(),
                    facts.accountType(),
                    facts.nidResult(),
                    facts.branchCode());

            return RiskCalculator.evaluate(matrix, answers);
        });
    }

    /**
     * Stores the score as a snapshot, keyed on the case.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param evaluation    what the calculation produced
     */
    public void storeSnapshot(UUID clientId, UUID applicationId, RiskEvaluation evaluation) {
        tenantScope.inScope(clientId, () -> {
            store(clientId, applicationId, evaluation);

            log.info("Application {} of tenant {} scored {} ({}), matrix version {}",
                    applicationId, clientId, evaluation.score(), evaluation.grade(),
                    evaluation.matrixVersion());

            return null;
        });
    }

    /**
     * Stores the score.
     *
     * <p><strong>THE SNAPSHOT IS WRITTEN ON THE CLIENT POOL, IN THE CLIENT SCOPE.</strong>
     * The score lives in the {@code client} schema, and the {@code client} role holds no
     * privilege on {@code workflow} — so the case's columns are NOT written here. They
     * are written by the workflow module, which owns the table, as part of the case's own
     * INSERT.
     *
     * <p><strong>A SCORE IS WRITTEN ONCE, AND NEVER EDITED.</strong> The write is an
     * {@code ON CONFLICT DO NOTHING}, not an {@code ON CONFLICT DO UPDATE} — and that is
     * not a style choice. The {@code tenant_risk_scores} table is granted {@code SELECT}
     * and {@code INSERT} and deliberately NOT {@code UPDATE}, because a score that can be
     * edited is not a record of what was computed. An {@code ON CONFLICT DO UPDATE} needs
     * the UPDATE privilege, so using one would mean granting the very privilege the
     * design withholds — and the statement would fail at runtime with "permission denied
     * for table tenant_risk_scores" in every deployment where the grant was right.
     *
     * <p>So a case that already has a score KEEPS IT. A case scored again — by a second
     * submission, or by a repair — does not have its original snapshot rewritten with
     * newer rules, because the snapshot's whole purpose is to say what the case looked
     * like when it was judged. The conflict is logged rather than swallowed, so a
     * re-score is visible to whoever reads the log.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @param evaluation    what the calculation produced
     */
    private void store(UUID clientId, UUID applicationId, RiskEvaluation evaluation) {
        String breakdown = renderBreakdown(evaluation);

        int written = clientJdbcTemplate.update("""
                INSERT INTO client.tenant_risk_scores
                    (client_id, application_id, score, grade, breakdown,
                     matrix_version, engine_version, source)
                VALUES (?, ?, ?, ?, ?::jsonb, ?, ?, 'AUTOMATIC')
                ON CONFLICT (client_id, application_id) DO NOTHING
                """,
                clientId,
                applicationId,
                java.math.BigDecimal.valueOf(evaluation.score()),
                evaluation.grade(),
                breakdown,
                evaluation.matrixVersion(),
                evaluation.engineVersion());

        if (written == 0) {
            log.info("Application {} of tenant {} already has a risk score, so the "
                    + "new one was not written — a score is a record of what the case "
                    + "looked like when it was judged, and it is not edited.",
                    applicationId, clientId);
        }
    }

    /**
     * Renders the breakdown for storage.
     *
     * <p><strong>THE SNAPSHOT IS READABLE, NOT A BLOB.</strong> A reviewer looking at a
     * case in two years reads this JSON, and so does a compliance reviewer asking why a
     * customer was graded HIGH. The rows carry the factor's code and label, the answer's
     * label, the points, the weight, the subtotal, and whether the factor was answered at
     * all. No personal data.
     *
     * @param evaluation what the calculation produced
     * @return the breakdown, as JSON
     */
    private String renderBreakdown(RiskEvaluation evaluation) {
        List<Map<String, Object>> rows = new java.util.ArrayList<>();
        for (RiskBreakdownRow row : evaluation.breakdown()) {
            Map<String, Object> rendered = new LinkedHashMap<>();
            rendered.put("factorCode", row.factorCode());
            rendered.put("factorLabel", row.factorLabel());
            rendered.put("customerValue", row.customerValue());
            rendered.put("valueCode", row.valueCode());
            rendered.put("points", row.points());
            rendered.put("weight", row.weight());
            rendered.put("subtotal", row.subtotal());
            rendered.put("missing", row.missing());
            rows.add(rendered);
        }

        Map<String, Object> snapshot = new LinkedHashMap<>();
        snapshot.put("rows", rows);

        try {
            return objectMapper.writeValueAsString(snapshot);
        } catch (Exception e) {
            throw new IllegalStateException(
                    "the risk breakdown could not be rendered, so the score cannot be "
                            + "stored: a stored score without its explanation would be a "
                            + "number a bank cannot defend.", e);
        }
    }

    /**
     * The score stored for a case, if there is one.
     *
     * @param clientId      the tenant
     * @param applicationId the case
     * @return the stored score, or null
     */
    public RiskScoreView read(UUID clientId, UUID applicationId) {
        return tenantScope.inScope(clientId, () -> {
            List<RiskScoreView> scores = clientJdbcTemplate.query("""
                    SELECT s.score, s.grade, s.breakdown, s.matrix_version,
                           s.engine_version, s.source, s.evaluated_at,
                           a.adjusted_grade, a.original_score, a.original_grade,
                           a.reason, a.adjusted_by, a.adjusted_at
                    FROM client.tenant_risk_scores s
                    LEFT JOIN LATERAL (
                        SELECT adjusted_grade, original_score, original_grade,
                               reason, adjusted_by, adjusted_at
                        FROM client.tenant_risk_adjustments
                        WHERE client_id = s.client_id
                          AND application_id = s.application_id
                        ORDER BY adjusted_at DESC
                        LIMIT 1
                    ) a ON true
                    WHERE s.client_id = ? AND s.application_id = ?
                    """, (resultSet, rowNum) -> {
                RiskScoreView base = new RiskScoreView(
                        resultSet.getBigDecimal("score"),
                        resultSet.getString("grade"),
                        parseBreakdown(resultSet.getString("breakdown")),
                        resultSet.getInt("matrix_version"),
                        resultSet.getString("engine_version"),
                        resultSet.getString("source"),
                        resultSet.getTimestamp("evaluated_at").toInstant(),
                        null);
                return base.adjusted(
                        resultSet.getString("adjusted_grade"),
                        resultSet.getBigDecimal("original_score"),
                        resultSet.getString("original_grade"),
                        resultSet.getString("reason"),
                        resultSet.getObject("adjusted_by", UUID.class),
                        resultSet.getTimestamp("adjusted_at") == null
                                ? null : resultSet.getTimestamp("adjusted_at").toInstant());
            }, clientId, applicationId);

            return scores.isEmpty() ? null : scores.get(0);
        });
    }

    /**
     * Parses a stored breakdown back into rows.
     *
     * @param json the stored JSON
     * @return the rows
     */
    private List<RiskBreakdownRow> parseBreakdown(String json) {
        List<RiskBreakdownRow> rows = new java.util.ArrayList<>();
        if (json == null || json.isBlank()) {
            return rows;
        }
        try {
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(json);
            com.fasterxml.jackson.databind.JsonNode array = root.get("rows");
            if (array == null) {
                return rows;
            }
            for (com.fasterxml.jackson.databind.JsonNode row : array) {
                rows.add(new RiskBreakdownRow(
                        text(row, "factorCode"),
                        text(row, "factorLabel"),
                        text(row, "customerValue"),
                        text(row, "valueCode"),
                        row.path("points").asDouble(),
                        row.path("weight").asDouble(),
                        row.path("subtotal").asDouble(),
                        row.path("missing").asBoolean(false)));
            }
        } catch (Exception e) {
            // A malformed snapshot must not blank the reviewer's page. The score and the
            // grade are still readable, and the breakdown comes back empty.
            log.warn("A stored risk breakdown could not be parsed", e);
        }
        return rows;
    }

    /**
     * A string field from a JSON node.
     *
     * @param node  the node
     * @param field the field's name
     * @return the value, or null
     */
    private String text(com.fasterxml.jackson.databind.JsonNode node, String field) {
        com.fasterxml.jackson.databind.JsonNode value = node.get(field);
        return value == null || value.isNull() ? null : value.asText();
    }
}
