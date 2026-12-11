package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientResponses;
import java.util.ArrayList;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The tenant's KYC-steps setting — which of the eight steps this bank asks its customers
 * for.
 *
 * <p><strong>THE TENANT COMES FROM THE CALLER, NEVER FROM THE REQUEST.</strong> Every
 * method here takes the tenant as an argument, and the caller is the controller, which
 * reads it from the JWT's claim. So a tenant administrator can only ever reach their own
 * bank — there is no request field that could name another one.
 *
 * <p><strong>THE SETTING IS REPLACED WHOLESALE, AND THE REPLACEMENT IS VALIDATED BEFORE
 * ANYTHING IS WRITTEN.</strong> A PUT names every step that is on. The validation runs
 * first — the mandatory step must be present, and every name must be one the platform
 * offers — and only a list that passes is written. A partially-applied change would leave
 * a tenant asking for a set of steps that is not any of the sets anybody chose.
 *
 * <p><strong>AND THE CHANGE IS AUDITED WITH ITS OLD AND NEW VALUE.</strong> "Which steps
 * does this bank ask for" is a question a bank's compliance reviewer asks, and "when did
 * that change" is the question they ask next. The audit row carries who, when, and both
 * lists.
 */
@Service
public class KycStepsService {

    private static final Logger log = LoggerFactory.getLogger(KycStepsService.class);

    /** The code for a request that names a step the platform does not offer. */
    public static final String UNKNOWN_STEP_CODE = "client.unknown_kyc_step";

    /** The code for a request that leaves out the mandatory step. */
    public static final String MANDATORY_STEP_MISSING_CODE = "client.mandatory_kyc_step_missing";

    /**
     * The read of a tenant's rows.
     *
     * <p>Ordered by the stored position, so the rows come back in the FIXED order the
     * platform enforces — not in the order the tenant happens to have written them.
     */
    private static final String SELECT_SQL = """
            SELECT step_type, enabled, position
            FROM client.tenant_kyc_steps
            WHERE client_id = ?
            ORDER BY position
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    public KycStepsService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            ClientAuditService auditService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
    }

    /**
     * Reads the tenant's setting — all eight steps, in the fixed order.
     *
     * <p><strong>A TENANT WITH NO ROWS GETS THE DEFAULT, AND NOT AN EMPTY LIST.</strong> The
     * migration backfills every existing tenant, so a tenant with no rows is a tenant
     * created after the migration by a path that did not write them. The answer for such a
     * tenant is "all eight", because that is the platform's default and it is what that
     * tenant's customers are getting.
     *
     * @param clientId the tenant
     * @return the eight steps, in the fixed order
     */
    public ClientResponses.KycStepsView read(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            Map<String, Boolean> stored = readStored(clientId);

            List<ClientResponses.KycStepView> steps = new ArrayList<>();
            for (KycStepSetting step : KycStepSetting.ordered()) {
                steps.add(new ClientResponses.KycStepView(
                        step.name(),
                        displayName(step),
                        step.position(),
                        stored.getOrDefault(step.name(), true),
                        step.isMandatory()));
            }

            return new ClientResponses.KycStepsView(steps);
        });
    }

    /**
     * Replaces the tenant's setting with the given list of enabled steps.
     *
     * <p><strong>THE VALIDATION RUNS BEFORE THE WRITE, AND IT NAMES WHAT IS WRONG.</strong>
     * A list naming a step the platform does not offer is refused with the unknown names;
     * a list that leaves out the mandatory step is refused by naming it. Both refusals
     * carry a code the console can branch on.
     *
     * @param clientId the tenant
     * @param requested the names of the steps that should be on
     * @param actorId who is changing them
     * @return the new setting — all eight steps, in the fixed order
     */
    public ClientResponses.KycStepsView update(UUID clientId, List<String> requested,
            UUID actorId) {

        return tenantScope.inScope(clientId, () -> {
            Set<String> wanted = new LinkedHashSet<>(requested);

            // THE UNKNOWN NAMES ARE COLLECTED, NOT JUST THE FIRST ONE.
            //
            // A console that sent two bad names would fix one, send it again, and be
            // refused again. Every unknown name comes back at once.
            List<String> unknown = new ArrayList<>();
            for (String name : wanted) {
                if (KycStepSetting.find(name).isEmpty()) {
                    unknown.add(name);
                }
            }

            if (!unknown.isEmpty()) {
                log.info("Tenant {} asked for step types the platform does not offer: {}",
                        clientId, unknown);
                throw new ClientExceptions.Unprocessable(
                        UNKNOWN_STEP_CODE,
                        "These are not KYC steps this platform offers: "
                                + String.join(", ", unknown) + ".",
                        Map.of("unknownSteps", unknown));
            }

            // THE MANDATORY STEP IS A FLOOR, AND THE FLOOR IS ENFORCED HERE.
            //
            // The request record has no flag for it, so it cannot be switched off by
            // accident — but it can be LEFT OUT, and a journey without a phone number is
            // not a journey the platform can complete or resume. So the omission is
            // refused, and the refusal names the step.
            List<String> missingMandatory = new ArrayList<>();
            for (KycStepSetting step : KycStepSetting.ordered()) {
                if (step.isMandatory() && !wanted.contains(step.name())) {
                    missingMandatory.add(step.name());
                }
            }

            if (!missingMandatory.isEmpty()) {
                log.info("Tenant {} asked for a step list without the mandatory step: {}",
                        clientId, missingMandatory);
                throw new ClientExceptions.Unprocessable(
                        MANDATORY_STEP_MISSING_CODE,
                        "These steps are required and cannot be switched off: "
                                + String.join(", ", missingMandatory) + ".",
                        Map.of("mandatorySteps", missingMandatory));
            }

            Map<String, Boolean> before = readStored(clientId);

            // THE OLD LIST IS THE STEPS THAT WERE ON, NOT THE ROWS.
            //
            // The trail answers "what did this tenant ask its customers before?", and the
            // rows answer "what does the tenant's setting look like?" — which for a step
            // that is OFF is not the same question. So the old value is rendered from the
            // steps that were enabled, and a tenant that has never changed anything
            // renders as all eight.
            Set<String> enabledBefore = new LinkedHashSet<>();
            for (KycStepSetting step : KycStepSetting.ordered()) {
                if (before.getOrDefault(step.name(), true)) {
                    enabledBefore.add(step.name());
                }
            }

            // THE ROWS ARE REPLACED, NOT MERGED.
            //
            // A step that is no longer on must not survive as an enabled row, so every
            // row for this tenant is set to the state the request asked for — and a step
            // the request did not mention is switched OFF.
            for (KycStepSetting step : KycStepSetting.ordered()) {
                boolean enabled = wanted.contains(step.name());
                clientJdbcTemplate.update("""
                        INSERT INTO client.tenant_kyc_steps
                            (client_id, step_type, enabled, position)
                        VALUES (?, ?, ?, ?)
                        ON CONFLICT (client_id, step_type)
                        DO UPDATE SET enabled = EXCLUDED.enabled, updated_at = now()
                        """,
                        clientId, step.name(), enabled, step.position());
            }

            // THE AUDIT ROW IS WRITTEN INSIDE THE CALLER'S TRANSACTION, AND IT NAMES BOTH
            // LISTS.
            //
            // The old list is rendered from the rows as they were BEFORE the write, and
            // the new list from the rows as they are AFTER — so the trail describes what
            // the tenant asked its customers, not an internal representation of it.
            auditService.record(clientId,
                    ClientAuditService.ChangeType.KYC_STEPS_CHANGED,
                    render(enabledBefore),
                    render(wanted),
                    actorId);

            log.info("Tenant {} now asks its customers for {} of the eight KYC steps",
                    clientId, wanted.size());

            return read(clientId);
        });
    }

    /**
     * The tenant's stored rows, keyed by step type.
     *
     * @param clientId the tenant
     * @return each step's enabled flag
     */
    private Map<String, Boolean> readStored(UUID clientId) {
        Map<String, Boolean> stored = new java.util.LinkedHashMap<>();
        clientJdbcTemplate.query(SELECT_SQL,
                resultSet -> {
                    stored.put(resultSet.getString("step_type"),
                            resultSet.getBoolean("enabled"));
                },
                clientId);
        return stored;
    }

    /**
     * The step's name, as the console shows it.
     *
     * <p><strong>THE NAME IS THE STEP TYPE, HUMANISED — NOT A SEPARATE LOOKUP TABLE.</strong>
     * The display name is the platform's own vocabulary, so the console and the customer's
     * screen cannot disagree about what a step is. A name that were stored separately
     * would be a second place for the two to drift apart.
     *
     * @param step the step
     * @return the name to show
     */
    private String displayName(KycStepSetting step) {
        String[] words = step.name().split("_");
        StringBuilder rendered = new StringBuilder();
        for (String word : words) {
            if (rendered.length() > 0) {
                rendered.append(' ');
            }
            rendered.append(word.charAt(0)).append(word.substring(1).toLowerCase(java.util.Locale.ROOT));
        }
        return rendered.toString();
    }

    /**
     * Renders a set of step types as the audit trail carries them.
     *
     * <p><strong>THE LIST IS RENDERED IN THE FIXED ORDER, NOT IN THE ORDER IT WAS
     * WRITTEN.</strong> The trail is read by a person asking "what changed", and two
     * renders of the same set that differ only in order are two answers to one question.
     *
     * @param steps the step types
     * @return the rendered list
     */
    private String render(Set<String> steps) {
        List<String> ordered = new ArrayList<>();
        for (KycStepSetting step : KycStepSetting.ordered()) {
            if (steps.contains(step.name())) {
                ordered.add(step.name());
            }
        }
        return String.join(",", ordered);
    }
}
