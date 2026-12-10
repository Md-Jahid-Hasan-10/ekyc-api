package com.ekyc.api.session.step;

import com.ekyc.contracts.domain.StepType;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;

/**
 * Reads the PER-STEP configuration a customer needs to render a step.
 *
 * <p><strong>WHAT THIS IS FOR.</strong> A step is not only its type. The branch step
 * needs to know whether the customer chooses a branch or the bank assigns one, and which
 * branches exist; the questionnaire step needs the bank's questions and their rules. The
 * client cannot invent any of it — a bank that publishes a config with eleven branches and
 * a bank that publishes one with three are different products, and the customer sees the
 * difference on their phone.
 *
 * <p><strong>WHERE THE CONFIGURATION COMES FROM, AND WHY IT IS THE PINNED VERSION.</strong>
 * The configuration is part of the tenant's published config version — the same snapshot
 * the session pinned when it was created. A session that started under version 4 must
 * still be rendered under version 4's branches, three days later, because that is the
 * journey the customer began. Reading the CURRENTLY published version instead would let
 * a config publish change the questions under a customer who is halfway through answering
 * the old ones.
 *
 * <p><strong>THE STEP CONFIG LIVES IN THE PAYLOAD, NOT IN A TABLE OF ITS OWN.</strong> The
 * config version's {@code payload} is already a jsonb document that the session pins, and
 * the per-step configuration is part of that version's meaning — the same reason the risk
 * configuration and the step order live there. A separate table would need its own
 * versioning, its own pinning and its own consistency rules, and it would still have to
 * agree with the payload it came from.
 *
 * <p><strong>THE KEY IS THE STEP TYPE, AND THE VALUE IS THE STEP'S OWN CONFIG.</strong> A
 * map keyed by step type, so a step's configuration is found by naming the step and
 * nothing else is consulted.
 */
@Component
public class StepConfigRepository {

    /**
     * The pinned config version's payload.
     *
     * <p><strong>IT READS THE PAYLOAD, NOT THE RELATIONAL VIEW.</strong> The
     * {@code client.module_config} rows are the platform's own understanding of the
     * step ORDER — which steps run, in what order, whether they are required. They carry
     * no configuration, because a flag is not configuration. The payload is the version's
     * full content.
     */
    private static final String SELECT_PAYLOAD_SQL = """
            SELECT payload::text
            FROM client.config_versions
            WHERE id = ? AND client_id = ?
            """;

    /**
     * The step configuration, as it comes off the payload.
     *
     * <p><strong>THE EXTRACTION IS DEFENSIVE AT EVERY LEVEL, AND THAT IS THE POINT.</strong>
     * The payload is a jsonb document that a tenant admin wrote, so its shape is not
     * guaranteed by the database — only by the platform's own validation, which runs at
     * publish time and covers the step ORDER rather than the per-step configuration. So
     * this reads defensively: a missing key, a value that is not an object, a step type
     * that is not a known step — each is skipped rather than thrown.
     *
     * <p><strong>WHY A MALFORMED CONFIG MUST NOT BREAK THE JOURNEY.</strong> The
     * configuration is an INPUT to rendering a step, not the step itself. A customer who
     * cannot see the branch list is better served by a step that renders its fallback
     * than by a 500 that ends the session — and the bank learns about the malformed
     * config from the server's log, not from a customer who gave up.
     */
    private static final String STEP_CONFIG_PATH = "stepConfig";

    private final JdbcTemplate clientJdbcTemplate;

    private final com.fasterxml.jackson.databind.ObjectMapper objectMapper;

    public StepConfigRepository(
            @Qualifier("clientJdbcTemplate") JdbcTemplate clientJdbcTemplate,
            com.fasterxml.jackson.databind.ObjectMapper objectMapper) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.objectMapper = objectMapper;
    }

    /**
     * The per-step configuration of a pinned config version.
     *
     * <p>MUST run inside the CLIENT tenant scope — the query reads
     * {@code client.config_versions}, which carries the tenant policy.
     *
     * @param clientId        the tenant
     * @param configVersionId the pinned config version
     * @return each step type's configuration, keyed by step type
     */
    public Map<StepType, Map<String, Object>> stepConfig(UUID clientId,
            UUID configVersionId) {

        Optional<String> payload = clientJdbcTemplate.query(SELECT_PAYLOAD_SQL,
                (resultSet, rowNum) -> resultSet.getString("payload"),
                configVersionId, clientId)
                .stream().findFirst();

        if (payload.isEmpty() || payload.get() == null || payload.get().isBlank()) {
            return Map.of();
        }

        try {
            com.fasterxml.jackson.databind.JsonNode root = objectMapper.readTree(payload.get());

            com.fasterxml.jackson.databind.JsonNode stepConfig = root.get(STEP_CONFIG_PATH);

            if (stepConfig == null || !stepConfig.isObject()) {
                return Map.of();
            }

            Map<StepType, Map<String, Object>> config = new java.util.LinkedHashMap<>();

            stepConfig.fields().forEachRemaining(entry -> {
                // AN UNKNOWN STEP TYPE IS SKIPPED, NOT AN ERROR.
                //
                // The payload is written by a tenant admin, and a config that names a step
                // the platform does not have is a config written against a newer contract.
                // Refusing to read the whole map because of one unknown key would take
                // every OTHER step's configuration down with it.
                StepType stepType;
                try {
                    stepType = StepType.valueOf(entry.getKey());
                } catch (IllegalArgumentException unknownStep) {
                    return;
                }

                if (!entry.getValue().isObject()) {
                    return;
                }

                config.put(stepType, objectMapper.convertValue(entry.getValue(),
                        new com.fasterxml.jackson.core.type.TypeReference<>() {
                        }));
            });

            return config;
        } catch (com.fasterxml.jackson.core.JsonProcessingException malformed) {
            // A payload that is not valid JSON cannot be a payload the platform wrote, but
            // the column is jsonb and a hand-edited row can still surprise us. The
            // journey continues without configuration.
            org.slf4j.LoggerFactory.getLogger(StepConfigRepository.class)
                    .warn("The pinned config version's payload could not be read as JSON; the "
                            + "steps will render without their configuration", malformed);
            return Map.of();
        }
    }
}
