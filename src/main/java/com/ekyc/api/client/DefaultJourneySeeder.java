package com.ekyc.api.client;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The platform's default journey, and the writing of it for a tenant that has none.
 *
 * <p><strong>A TENANT THAT HAS NEVER BEEN GIVEN A JOURNEY CANNOT START ONE, AND THAT IS
 * A DEFECT IN THE ONBOARDING RATHER THAN IN THE TENANT.</strong> A session pins the
 * published configuration version it is verified under — there has to be one to pin — so
 * a tenant with no published version cannot start a journey at all. The console does not
 * pretend otherwise: the tenant administrator's "Create link" button is on the page, the
 * steps toggle is on the page, and clicking the button used to answer {@code 500
 * request.failed} — which told the administrator the platform was broken when the truth
 * was that the platform had never given their bank a journey.
 *
 * <p><strong>THE JOURNEY IS THE TENANT'S TO CONFIGURE, BUT NOT TO INVENT FROM NOTHING.</strong>
 * The bank's own server publishes a configuration version through {@code
 * /api/v1/client/config-versions}, and that version is what a session pins. But that
 * route is the BANK'S SERVER calling IN — it needs an API key the tenant does not have
 * until it has been onboarded and configured. So a tenant that has just been onboarded
 * sits in a gap: the thing that would give it a journey is not yet reachable.
 *
 * <p><strong>SO THE PLATFORM WRITES THE DEFAULT, AND THE TENANT CHANGES IT LATER.</strong>
 * This is the same shape the risk matrix already uses — see
 * {@code RiskMatrixService.ensureDefaultMatrix}, whose own note says that "a tenant that
 * exists without a matrix is a defect, and this is where it is repaired". The difference
 * between that repair and this one is that the risk matrix is repaired on READ, while the
 * journey is written ONCE at onboarding — a journey is a published record that sessions
 * pin, and a session that pinned a version written behind its back would be a session
 * verified under a configuration the bank never saw.
 *
 * <p><strong>AND THE WRITE IS IDEMPOTENT, SO IT CAN BE RUN AGAIN.</strong> The tenant
 * that already has a published version keeps it: the default is written only for a tenant
 * that has none. So the migration that repairs the tenants onboarded before this code
 * existed, and the onboarding that writes it for a tenant onboarded after it, are the
 * SAME rule — "a tenant with no published journey gets the platform's default" — and
 * neither can overwrite a bank's own journey.
 *
 * <p><strong>THE DEFAULT IS THE PLATFORM'S NINE STEPS, IN THE PLATFORM'S ORDER.</strong>
 * The set and the order come from {@link KycStepSetting}, which is where they already
 * live — the same enum the console's steps toggle is written from. So the default journey
 * and the console's list of steps cannot drift apart: there is one list, and the default
 * is built from it.
 */
@Service
public class DefaultJourneySeeder {

    private static final Logger log = LoggerFactory.getLogger(DefaultJourneySeeder.class);

    /**
     * The published version's row.
     *
     * <p><strong>THE PAYLOAD IS THE PLATFORM'S DEFAULT, AND IT IS THE WHOLE TRUTH.</strong>
     * The payload's {@code modules} are the journey's shape; the relational
     * {@code client.module_config} rows are what the session reads. Both are written from
     * the same list, so they cannot disagree.
     */
    private static final String INSERT_VERSION_SQL = """
            INSERT INTO client.config_versions
                (id, client_id, version, status, payload, published_at, created_at)
            VALUES (?, ?, 1, 'PUBLISHED', ?::jsonb, now(), now())
            ON CONFLICT (client_id, version) DO NOTHING
            RETURNING id
            """;

    /**
     * The module row for one step.
     */
    private static final String INSERT_MODULE_SQL = """
            INSERT INTO client.module_config
                (client_id, config_version_id, step_type, enabled, required,
                 position, depends_on, failure_policy)
            VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)
            ON CONFLICT (config_version_id, step_type) DO NOTHING
            """;

    /**
     * Whether the tenant already has a published journey.
     */
    private static final String HAS_PUBLISHED_SQL = """
            SELECT 1
            FROM client.config_versions
            WHERE client_id = ? AND status = 'PUBLISHED'
            LIMIT 1
            """;

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    public DefaultJourneySeeder(
            @Qualifier("clientJdbcTemplate") JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
    }

    /**
     * Gives the tenant the platform's default journey, if it has none.
     *
     * <p><strong>THE TENANT THAT ALREADY HAS A JOURNEY KEEPS IT.</strong> A bank's own
     * published configuration is that bank's decision, and this never overwrites it. The
     * check and the write are in one transaction, so two callers racing to onboard the
     * same name cannot both write a version 1 — the second's insert conflicts and does
     * nothing.
     *
     * @param clientId the tenant
     * @return true when the default was written, false when the tenant already had one
     */
    public boolean seedIfAbsent(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            boolean hasPublished = !clientJdbcTemplate.query(
                    HAS_PUBLISHED_SQL,
                    (resultSet, rowNum) -> resultSet.getInt(1),
                    clientId).isEmpty();

            if (hasPublished) {
                // THE TENANT'S OWN JOURNEY IS NOT TO BE TOUCHED.
                return false;
            }

            List<ModuleRow> modules = defaultModules();

            UUID versionId = UUID.randomUUID();
            String payload = renderPayload(modules);

            java.util.List<UUID> inserted = clientJdbcTemplate.query(
                    INSERT_VERSION_SQL,
                    (resultSet, rowNum) -> resultSet.getObject("id", UUID.class),
                    versionId,
                    clientId,
                    payload);

            if (inserted.isEmpty()) {
                // ANOTHER CALLER WON THE RACE AND WROTE VERSION 1 FIRST. Theirs is the
                // tenant's journey now, and it is the same default — so the tenant is
                // in the state this method was asked to produce, and nothing is raised.
                return false;
            }

            for (ModuleRow module : modules) {
                clientJdbcTemplate.update(
                        INSERT_MODULE_SQL,
                        clientId,
                        versionId,
                        module.stepType(),
                        module.enabled(),
                        module.required(),
                        module.position(),
                        module.dependsOnJson(),
                        module.failurePolicy());
            }

            log.info("Tenant {} was onboarded without a journey, so the platform's default "
                    + "was published for it — {} steps, version 1", clientId, modules.size());

            return true;
        });
    }

    /**
     * The platform's default journey — the nine steps, in the platform's order.
     *
     * <p><strong>THE LIST IS BUILT FROM {@link KycStepSetting}, NOT WRITTEN OUT AGAIN.</strong>
     * The console's steps toggle is written from that enum, and the platform's fixed order
     * is its position field. Writing the nine names here as well would be a second list
     * that could drift from the first — and a drift between "the steps the tenant is
     * offered" and "the steps the tenant's journey contains" is a customer who is asked
     * for a step the platform does not run, or a step that is never asked for.
     *
     * <p><strong>THE PREREQUISITES COME FROM THE PLATFORM'S REGISTRY, NOT FROM HERE.</strong>
     * The registry's prerequisite chain is what the runtime ENFORCES; the session's rows
     * carry a copy of it so that a pinned session's shape is readable without the
     * registry. The chain for the account-opening steps is a chain — each one requires
     * the one before it — and the identity steps hang off the phone.
     */
    private List<ModuleRow> defaultModules() {
        List<ModuleRow> modules = new ArrayList<>();

        for (KycStepSetting step : KycStepSetting.ordered()) {
            modules.add(new ModuleRow(
                    step.name(),
                    true,
                    step.isMandatory(),
                    step.position(),
                    dependsOnFor(step),
                    "HALT"));
        }

        return modules;
    }

    /**
     * The prerequisites of one step, in the platform's vocabulary.
     *
     * <p><strong>THE CHAIN IS THE ACCOUNT-OPENING CHAIN, AND IT HUNG OFF THE PHONE.</strong>
     * The customer cannot be asked for their particulars before the platform knows who
     * they are, and it cannot know who they are before the phone is verified — so every
     * step after the phone hangs off the phone, and the account-opening steps hang off
     * each other. This is the registry's chain, written out for the default because the
     * default is written to the DATABASE and the registry is not consulted there.
     */
    private List<String> dependsOnFor(KycStepSetting step) {
        return switch (step) {
            case PHONE_OTP -> List.of();
            case BRANCH_DETAILS -> List.of();
            case NID_VERIFICATION -> List.of("PHONE_OTP");
            case FACE_VERIFICATION -> List.of("NID_VERIFICATION");
            case CUSTOMER_INFORMATION -> List.of("NID_VERIFICATION");
            case ACCOUNT_TYPE -> List.of("CUSTOMER_INFORMATION");
            case ACCOUNT_INFORMATION -> List.of("ACCOUNT_TYPE");
            case NOMINEE_INFORMATION -> List.of("ACCOUNT_INFORMATION");
            case SERVICE_ENROLLMENT -> List.of("NOMINEE_INFORMATION");
        };
    }

    /**
     * The published version's payload.
     *
     * <p><strong>IT CARRIES THE SAME MODULES THE RELATIONAL ROWS CARRY.</strong> The
     * payload is what the bank's own server reads back; the relational rows are what the
     * session reads. One list, written to both — so the two cannot say different things
     * about the same journey.
     *
     * <p><strong>AND THE BRANCH STEP'S MODE IS IN IT, AND IT WAS NOT AT FIRST.</strong>
     * The payload used to be written with an empty {@code stepConfig}, and that was a real
     * defect: a tenant onboarded with the default journey got a {@code BRANCH_DETAILS}
     * step whose configuration was empty. The client read no mode from it, fell back to
     * "the bank assigns the branch", showed the customer "Your branch has already been
     * assigned" and NO branch list, and submitted an empty branch id — which the server
     * refused with "branchId — is required". The customer could neither complete the
     * step nor see what it was asking.
     *
     * <p>So the mode is written here, from the same place the server reads its default
     * from — {@link BranchCatalog#DEFAULT_MODE} — so the seeded journey and the server's
     * own default cannot disagree.
     *
     * <p><strong>AND THE ACCOUNT-TYPE STEP'S OPTIONS ARE IN IT TOO, AND THEY WERE NOT AT
     * FIRST.</strong> The payload used to be written with a {@code stepConfig} that named
     * the branch step and nothing else — so every tenant onboarded through the default
     * journey had an {@code ACCOUNT_TYPE} step whose configuration was empty. The client
     * reads the options from that configuration, found none, and rendered the step's
     * legend with NO options under it: the customer was asked which kind of account they
     * wanted to open, and the page offered them nothing to pick. The server would have
     * accepted any of the five default types, so the step was answerable in principle and
     * impossible in practice.
     *
     * <p>So the account types and their labels are written here too, from
     * {@link AccountTypeCatalog} — the same list the validator accepts and the same
     * labels the client offers. The three cannot drift apart, because they are one list
     * read by three processes.
     *
     * <p><strong>AND EVERY OTHER STEP'S CONFIGURATION IS WRITTEN HERE TOO, AND IT WAS NOT
     * AT FIRST.</strong> The payload used to name two steps and no more — the branch
     * step's mode and the account types — so every tenant onboarded through this
     * seeder got a {@code CUSTOMER_INFORMATION} step with NO field list, an
     * {@code ACCOUNT_INFORMATION} step with NO currency list, and a
     * {@code SERVICE_ENROLLMENT} step with NO service list. The client read none of
     * them, found nothing, and rendered the first as a page with a title and a sentence
     * and NO inputs, the second as a currency dropdown that opened onto nothing, and
     * the third as a step with no radios — so the customer could not answer it, and the
     * server refused with three raw field names.
     *
     * <p>So the whole of the platform's default step configuration is written here, from
     * {@link com.ekyc.api.session.step.StepConfigCatalog} — the one list the renderer
     * and the validator read as well. A tenant onboarded now gets a journey whose every
     * step can actually be answered.
     */
    private String renderPayload(List<ModuleRow> modules) {
        StringBuilder json = new StringBuilder();
        json.append("{\"version\":1,\"modules\":[");

        for (int index = 0; index < modules.size(); index++) {
            ModuleRow module = modules.get(index);
            if (index > 0) {
                json.append(",");
            }
            json.append("{\"stepType\":\"").append(module.stepType()).append("\"")
                    .append(",\"enabled\":").append(module.enabled())
                    .append(",\"required\":").append(module.required())
                    .append(",\"position\":").append(module.position())
                    .append(",\"dependsOn\":").append(module.dependsOnJson())
                    .append(",\"failurePolicy\":\"").append(module.failurePolicy()).append("\"")
                    .append("}");
        }

        json.append("],\"stepConfig\":{");
        json.append("\"BRANCH_DETAILS\":{\"mode\":\"").append(
                com.ekyc.api.client.BranchCatalog.DEFAULT_MODE).append("\"}");
        json.append(",\"ACCOUNT_TYPE\":").append(renderAccountTypeConfig());
        json.append(",\"CUSTOMER_INFORMATION\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.CUSTOMER_INFORMATION)));
        json.append(",\"ACCOUNT_INFORMATION\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.ACCOUNT_INFORMATION)));
        json.append(",\"NOMINEE_INFORMATION\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.NOMINEE_INFORMATION)));
        json.append(",\"SERVICE_ENROLLMENT\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.SERVICE_ENROLLMENT)));
        json.append(",\"NID_VERIFICATION\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.NID_VERIFICATION)));
        json.append(",\"FACE_VERIFICATION\":").append(renderStepConfig(
                com.ekyc.api.session.step.StepConfigCatalog.defaultConfig(
                        com.ekyc.contracts.domain.StepType.FACE_VERIFICATION)));
        json.append("}}");

        return json.toString();
    }

    /**
     * One step's configuration, as it is written to the database.
     *
     * <p><strong>IT IS WRITTEN WITH THE PLATFORM'S OWN JSON WRITER, NOT BY HAND.</strong>
     * The rest of this class builds its JSON by string appending, because it was written
     * that way when the class had two things to write. A step's configuration is a
     * nested document — a list of fields, each with its own labels, its own type and
     * its own choices — and appending that by hand is how a missing brace gets written
     * into a payload that then cannot be parsed. So this one is written by the
     * platform's own mapper, which cannot produce malformed JSON.
     *
     * @param config the step's configuration
     * @return the configuration, as JSON
     */
    private String renderStepConfig(Map<String, Object> config) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(config);
        } catch (com.fasterxml.jackson.core.JsonProcessingException unwriteable) {
            // THE PLATFORM'S OWN CONFIGURATION COULD NOT BE WRITTEN. That is a defect in
            // this class, not in the tenant — and a journey published without it would
            // be a journey whose steps cannot be answered. So it is raised rather than
            // published.
            throw new IllegalStateException(
                    "The platform's default step configuration could not be written as JSON",
                    unwriteable);
        }
    }

    /**
     * The {@code ACCOUNT_TYPE} step's configuration, as it is written to the database.
     *
     * <p><strong>WHY THE LABELS ARE WRITTEN AND NOT LEFT TO THE CLIENT.</strong> The
     * client has its own fallback, so a customer would never be shown an identifier. But
     * the bank's own server reads this payload back, and a payload that names the
     * account types without naming their labels is a payload the bank cannot render.
     * Both are written, from the one catalog.
     *
     * <p><strong>AND THE JSON IS WRITTEN BY HAND, LIKE THE REST OF THIS CLASS.</strong>
     * The payload is built by string appending here, and a second JSON library would be
     * a second way of producing the same document — and the two could format it
     * differently, which is a checksum-visible difference for no reason.
     */
    private String renderAccountTypeConfig() {
        StringBuilder json = new StringBuilder();
        json.append("{\"accountTypes\":[");

        List<String> types = AccountTypeCatalog.DEFAULT_ACCOUNT_TYPES;
        for (int index = 0; index < types.size(); index++) {
            if (index > 0) {
                json.append(",");
            }
            json.append("\"").append(types.get(index)).append("\"");
        }

        json.append("],\"labels\":");
        appendLabels(json, AccountTypeCatalog.DEFAULT_LABELS_BN);
        json.append(",\"labelsEn\":");
        appendLabels(json, AccountTypeCatalog.DEFAULT_LABELS_EN);

        json.append("}");

        return json.toString();
    }

    /**
     * One map of labels, as it is written to the database.
     *
     * @param json   the JSON being built
     * @param labels the labels, by account type
     */
    private void appendLabels(StringBuilder json, java.util.Map<String, String> labels) {
        json.append("{");

        int index = 0;
        for (java.util.Map.Entry<String, String> entry : labels.entrySet()) {
            if (index > 0) {
                json.append(",");
            }
            json.append("\"").append(entry.getKey()).append("\":\"")
                    .append(entry.getValue()).append("\"");
            index++;
        }

        json.append("}");
    }

    /**
     * One step of the default journey, as it is written to the database.
     */
    private record ModuleRow(String stepType,
                              boolean enabled,
                              boolean required,
                              int position,
                              List<String> dependsOn,
                              String failurePolicy) {

        /**
         * The prerequisites, as the JSON array the column holds.
         */
        String dependsOnJson() {
            StringBuilder json = new StringBuilder("[");
            for (int index = 0; index < dependsOn.size(); index++) {
                if (index > 0) {
                    json.append(",");
                }
                json.append("\"").append(dependsOn.get(index)).append("\"");
            }
            return json.append("]").toString();
        }
    }
}
