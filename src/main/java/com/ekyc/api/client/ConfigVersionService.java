package com.ekyc.api.client;

import com.ekyc.api.client.model.ClientRequests;
import com.ekyc.api.client.model.ConfigVersion;
import com.ekyc.contracts.config.ConfigVersionPayload;
import com.ekyc.contracts.config.ModuleConfig;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * Config versions — draft, edit, publish.
 *
 * <p><strong>PUBLISHING IS ATOMIC, AND THE ATOMICITY IS THE WHOLE FEATURE.</strong>
 *
 * <p>Two facts have to hold at once:
 *
 * <ol>
 *   <li>A customer who started a flow under configuration version 3 must FINISH it under
 *       version 3, even if version 4 was published in the meantime.</li>
 *   <li>The operator must be able to say "the customer was verified under a configuration
 *       that required a liveness check", long after the fact.</li>
 * </ol>
 *
 * <p>A single mutable row cannot satisfy either. So each change creates a NEW ROW, and the
 * rows are immutable once published. The session pins its version, and an in-flight session
 * keeps the version it started with — which is not this service's job, but it is the reason
 * this service's job is shaped the way it is.
 *
 * <p><strong>THE PUBLISH IS ONE TRANSACTION, AND IT DOES FIVE THINGS IN ORDER.</strong>
 *
 * <ol>
 *   <li>ARCHIVES the currently published version, if there is one.</li>
 *   <li>MARKS the new version PUBLISHED, with the moment and the actor.</li>
 *   <li>REWRITES the {@code module_config} rows from the payload — because the payload is
 *       jsonb and the relational view is what the runtime reads, and the two must not be
 *       able to disagree.</li>
 *   <li>WRITES the audit row.</li>
 *   <li>COMMITS.</li>
 * </ol>
 *
 * <p>Any failure rolls all five back. A publish that archived the old version and then
 * failed to write the new one would leave the tenant with NO active configuration — and the
 * symptom would be a customer flow that cannot start, with no indication why.
 */
@Service
public class ConfigVersionService {

    private static final Logger log = LoggerFactory.getLogger(ConfigVersionService.class);

    private final JdbcTemplate clientJdbcTemplate;

    private final ClientTenantScope tenantScope;

    private final ClientAuditService auditService;

    public ConfigVersionService(
            @org.springframework.beans.factory.annotation.Qualifier("clientJdbcTemplate")
            JdbcTemplate clientJdbcTemplate,
            ClientTenantScope tenantScope,
            ClientAuditService auditService) {
        this.clientJdbcTemplate = clientJdbcTemplate;
        this.tenantScope = tenantScope;
        this.auditService = auditService;
    }

    // -------------------------------------------------------------------------
    //  Draft
    // -------------------------------------------------------------------------

    /**
     * Creates a DRAFT.
     *
     * <p><strong>THE DRAFT IS VALIDATED AT CREATION, NOT ONLY AT PUBLISH.</strong> The task
     * puts the validation rules under "VALIDATION ON PUBLISH", and they are enforced there —
     * but a draft that cannot be published is a draft the author will spend an hour on
     * before finding out. So the same validation runs at draft time and the author learns
     * immediately. The publish-time check is NOT skipped: the payload could have been
     * written by a different path, and the published version is the one that has to be
     * sound.
     *
     * @param clientId the tenant
     * @param request  the payload
     * @param actorId  who is drafting it
     * @return the new draft
     */
    public ConfigVersion createDraft(UUID clientId, ClientRequests.CreateConfigVersion request,
            UUID actorId) {

        validate(request.payload());

        return tenantScope.inScope(clientId, () -> {
            int version = nextVersionNumber(clientId);

            UUID id = UUID.randomUUID();
            Instant now = Instant.now();

            clientJdbcTemplate.update("""
                    INSERT INTO client.config_versions
                        (id, client_id, version, status, payload, created_at, created_by)
                    VALUES (?, ?, ?, 'DRAFT', ?::jsonb, ?, ?)
                    """,
                    id,
                    clientId,
                    version,
                    toJson(request.payload()),
                    java.sql.Timestamp.from(now),
                    actorId);

            writeModuleConfig(clientId, id, request.payload());

            log.info("Config version {} (v{}) was drafted for tenant {}", id, version, clientId);

            return new ConfigVersion(id, clientId, version, ConfigVersion.STATUS_DRAFT,
                    request.payload(), null, null, now, actorId);
        });
    }

    // -------------------------------------------------------------------------
    //  Edit
    // -------------------------------------------------------------------------

    /**
     * Edits a DRAFT.
     *
     * <p><strong>A PUBLISHED VERSION IS IMMUTABLE, AND THE UPDATE REFUSES IT IN THE
     * DATABASE, NOT ONLY IN THE APPLICATION.</strong> The UPDATE's WHERE clause carries
     * {@code status = 'DRAFT'}, so even a bug in the application code cannot edit a
     * published version — the query would match no row. The application's check is there to
     * produce a good error message; the database's check is there to make the rule true.
     *
     * @param clientId the tenant
     * @param versionId the version to edit
     * @param request   the replacement payload
     * @param actorId   who is editing it
     * @return the edited draft
     */
    public ConfigVersion updateDraft(UUID clientId, UUID versionId,
            ClientRequests.UpdateConfigVersion request, UUID actorId) {

        validate(request.payload());

        return tenantScope.inScope(clientId, () -> {
            ConfigVersion existing = readVersion(clientId, versionId);

            if (existing == null) {
                throw new ClientExceptions.NotFound(
                        "No config version with that id exists for this tenant.");
            }

            if (!existing.isEditable()) {
                throw new ClientExceptions.ImmutableResource(
                        "A published config version is immutable. Publish a new version "
                                + "instead.");
            }

            clientJdbcTemplate.update("""
                    UPDATE client.config_versions
                    SET payload = ?::jsonb
                    WHERE id = ? AND client_id = ? AND status = 'DRAFT'
                    """,
                    toJson(request.payload()),
                    versionId,
                    clientId);

            // The relational view is rewritten from the payload. It is DELETEd and
            // re-INSERTed rather than UPDATEd because the payload's module list may have
            // gained or lost steps, and a diff would have to handle both.
            clientJdbcTemplate.update("""
                    DELETE FROM client.module_config
                    WHERE config_version_id = ? AND client_id = ?
                    """, versionId, clientId);

            writeModuleConfig(clientId, versionId, request.payload());

            return new ConfigVersion(existing.id(), existing.clientId(), existing.version(),
                    existing.status(), request.payload(), existing.publishedAt(),
                    existing.publishedBy(), existing.createdAt(), existing.createdBy());
        });
    }

    // -------------------------------------------------------------------------
    //  Publish
    // -------------------------------------------------------------------------

    /**
     * Publishes a draft.
     *
     * <p><strong>THE NEW VERSION BECOMES ACTIVE FOR NEW SESSIONS, AND IN-FLIGHT SESSIONS
     * KEEP THE VERSION THEY STARTED WITH.</strong> The second half is not this service's
     * doing — the session pins its version when it is created — but it is why archiving the
     * old version is safe. Archiving does not invalidate a pinned session; it only means
     * the archived version is no longer the one new sessions start on.
     *
     * @param clientId the tenant
     * @param request  the version to publish
     * @param actorId  who is publishing it
     * @return the published version
     */
    public ConfigVersion publish(UUID clientId, ClientRequests.PublishConfigVersion request,
            UUID actorId) {

        return tenantScope.inScope(clientId, () -> {
            ConfigVersion existing = readVersion(clientId, request.configVersionId());

            if (existing == null) {
                throw new ClientExceptions.NotFound(
                        "No config version with that id exists for this tenant.");
            }

            if (!existing.isEditable()) {
                throw new ClientExceptions.ImmutableResource(
                        "A config version that is not a draft cannot be published. "
                                + "Publishing it again is rejected — publish a new version "
                                + "instead.");
            }

            // THE PAYLOAD IS VALIDATED AT PUBLISH TIME, EVEN THOUGH IT WAS VALIDATED AT
            // DRAFT TIME.
            //
            // The task puts these rules under "VALIDATION ON PUBLISH", and that is where
            // they belong: the PUBLISHED version is the one customers are verified under, so
            // it is the one that must be sound. Validating only at draft time would trust
            // that nothing changed the row in between — and the row is writable by anything
            // holding the client role.
            validate(existing.payload());

            Instant now = Instant.now();

            // STEP 1 — archive the currently published version.
            //
            // The old version WAS published: customers were verified under it, and it is
            // no longer the one new flows start on. ARCHIVED is not the same as DRAFT, and
            // the distinction is what keeps "was this customer verified under a published
            // configuration?" answerable.
            clientJdbcTemplate.update("""
                    UPDATE client.config_versions
                    SET status = 'ARCHIVED'
                    WHERE client_id = ? AND status = 'PUBLISHED'
                    """, clientId);

            // STEP 2 — publish the new version.
            //
            // The WHERE clause carries status = 'DRAFT', so a version that is not a draft
            // cannot be published even if the check above were removed.
            int published = clientJdbcTemplate.update("""
                    UPDATE client.config_versions
                    SET status = 'PUBLISHED',
                        published_at = ?,
                        published_by = ?
                    WHERE id = ? AND client_id = ? AND status = 'DRAFT'
                    """,
                    java.sql.Timestamp.from(now),
                    actorId,
                    request.configVersionId(),
                    clientId);

            if (published == 0) {
                // The row changed under us — the version was published by someone else
                // between the read and the write. The transaction rolls back, so the
                // archive above is undone too.
                throw new ClientExceptions.ImmutableResource(
                        "A config version that is not a draft cannot be published.");
            }

            // STEP 3 — rewrite the relational view from the payload.
            //
            // The payload is jsonb and the module_config rows are what the runtime reads.
            // They are written together, in the same transaction, so they cannot disagree.
            clientJdbcTemplate.update("""
                    DELETE FROM client.module_config
                    WHERE config_version_id = ? AND client_id = ?
                    """, request.configVersionId(), clientId);

            writeModuleConfig(clientId, request.configVersionId(), existing.payload());

            // STEP 4 — the audit row.
            //
            // In the same transaction as the publish, so the trail cannot say one thing
            // while the configuration says another.
            //
            // THE KIND OF ACTOR IS DERIVED FROM THE CREDENTIAL, NOT HARDCODED. This
            // endpoint is on the API route, so the credential is the bank's API key — and
            // a publish made by the bank's server must not be recorded as a person's act.
            auditService.record(clientId, ClientAuditService.ChangeType.CONFIG_VERSION_PUBLISHED,
                    null, "v" + existing.version() + " published", actorId);

            log.info("Config version {} (v{}) was published for tenant {} by {}",
                    request.configVersionId(), existing.version(), clientId, actorId);

            return new ConfigVersion(existing.id(), existing.clientId(), existing.version(),
                    ConfigVersion.STATUS_PUBLISHED, existing.payload(), now, actorId,
                    existing.createdAt(), existing.createdBy());
        });
    }

    // -------------------------------------------------------------------------
    //  Read
    // -------------------------------------------------------------------------

    /**
     * Lists the tenant's versions, newest first.
     *
     * @param clientId the tenant
     * @return the versions
     */
    public List<ConfigVersion> list(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<ConfigVersionRow> rows = clientJdbcTemplate.query("""
                    SELECT id, client_id, version, status, payload::text, published_at,
                           published_by, created_at, created_by
                    FROM client.config_versions
                    WHERE client_id = ?
                    ORDER BY version DESC
                    """, (resultSet, rowNum) -> new ConfigVersionRow(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getInt("version"),
                            resultSet.getString("status"),
                            resultSet.getString("payload"),
                            toInstant(resultSet.getTimestamp("published_at")),
                            resultSet.getObject("published_by", UUID.class),
                            toInstant(resultSet.getTimestamp("created_at")),
                            resultSet.getObject("created_by", UUID.class)),
                    clientId);

            List<ConfigVersion> versions = new ArrayList<>();
            for (ConfigVersionRow row : rows) {
                versions.add(new ConfigVersion(row.id(), row.clientId(), row.version(),
                        row.status(), parsePayload(row.payload()), row.publishedAt(),
                        row.publishedBy(), row.createdAt(), row.createdBy()));
            }
            return versions;
        });
    }

    /**
     * The tenant's ACTIVE version, or null when it has none.
     *
     * @param clientId the tenant
     * @return the published version, or null
     */
    public ConfigVersion activeVersion(UUID clientId) {
        return tenantScope.inScope(clientId, () -> {
            List<ConfigVersionRow> rows = clientJdbcTemplate.query("""
                    SELECT id, client_id, version, status, payload::text, published_at,
                           published_by, created_at, created_by
                    FROM client.config_versions
                    WHERE client_id = ? AND status = 'PUBLISHED'
                    ORDER BY version DESC
                    LIMIT 1
                    """, (resultSet, rowNum) -> new ConfigVersionRow(
                            resultSet.getObject("id", UUID.class),
                            resultSet.getObject("client_id", UUID.class),
                            resultSet.getInt("version"),
                            resultSet.getString("status"),
                            resultSet.getString("payload"),
                            toInstant(resultSet.getTimestamp("published_at")),
                            resultSet.getObject("published_by", UUID.class),
                            toInstant(resultSet.getTimestamp("created_at")),
                            resultSet.getObject("created_by", UUID.class)),
                    clientId);

            if (rows.isEmpty()) {
                return null;
            }

            ConfigVersionRow row = rows.get(0);
            return new ConfigVersion(row.id(), row.clientId(), row.version(), row.status(),
                    parsePayload(row.payload()), row.publishedAt(), row.publishedBy(),
                    row.createdAt(), row.createdBy());
        });
    }

    // -------------------------------------------------------------------------
    //  Internals
    // -------------------------------------------------------------------------

    /**
     * The validation rules, applied to a payload.
     *
     * <p><strong>THE CONTRACT LIBRARY OWNS MOST OF THEM, AND THAT IS THE POINT.</strong>
     * {@link ModuleConfig#validate(List)} already checks the duplicate modules, the missing
     * and duplicate positions, the dependencies on unconfigured or disabled steps, the
     * dependencies that run after the step that needs them, the dependency cycles, and the
     * PRD §5.2 floors (PHONE_OTP enabled, required and at position 0; BRANCH_DETAILS
     * required). The rule is written down once, in the shared contract, so that the
     * publisher and the runtime cannot drift.
     *
     * <p>What the contract does NOT know is the task's two extra rules, which are about the
     * COMBINATION of steps rather than about any one step's shape:
     *
     * <ul>
     *   <li>FACE_MATCH requires LIVENESS and ID_VERIFICATION.</li>
     *   <li>NFC_VERIFICATION requires ID_VERIFICATION.</li>
     * </ul>
     *
     * <p><strong>AND THE FLOORS THE CONTRACT DOES NOT CARRY: PHONE_OTP MUST BE ENABLED AND
     * BRANCH_DETAILS MUST BE ENABLED.</strong> The contract checks that BRANCH_DETAILS is
     * REQUIRED — but a required step can still be disabled, and a disabled required step is
     * a step that never runs and can never be skipped, which is not a coherent state. So
     * both mandatory steps must be ENABLED as well as required.
     *
     * @param payload the payload to check
     * @throws ClientExceptions.InvalidConfigPayload if the payload is not sound
     */
    private void validate(ConfigVersionPayload payload) {
        ModuleConfig.ValidationResult result = payload.validate();

        List<String> violations = new ArrayList<>(result.violations());

        violations.addAll(checkStepCombinations(payload));

        if (!violations.isEmpty()) {
            throw new ClientExceptions.InvalidConfigPayload(violations);
        }
    }

    /**
     * The rules about which step may be enabled alongside which.
     *
     * <p>Each violation names the offending step and the rule it broke, so that the client
     * can fix the config from the message alone — which is what the task asks for.
     *
     * @param payload the payload to check
     * @return the violations found
     */
    private List<String> checkStepCombinations(ConfigVersionPayload payload) {
        List<String> violations = new ArrayList<>();

        ModuleConfig faceMatch = payload.moduleFor(com.ekyc.contracts.domain.StepType.FACE_MATCH);
        if (faceMatch != null && faceMatch.enabled()) {
            violations.addAll(requireEnabled(payload, com.ekyc.contracts.domain.StepType.LIVENESS,
                    "FACE_MATCH is enabled but LIVENESS is not — a face match needs a live "
                            + "face to match against"));
            violations.addAll(requireEnabled(payload,
                    com.ekyc.contracts.domain.StepType.ID_VERIFICATION,
                    "FACE_MATCH is enabled but ID_VERIFICATION is not — a face match needs a "
                            + "document to match against"));
        }

        // NFC_VERIFICATION IS NOT IN THE StepType ENUM IN THIS VERSION OF THE CONTRACTS
        // LIBRARY.
        //
        // The task requires the rule ("NFC_VERIFICATION enabled ⇒ ID_VERIFICATION
        // enabled"), and the rule is written here so that it takes effect the moment the
        // enum grows the constant.
        //
        // BUT IT CANNOT FIRE TODAY, AND THE CODE SAYS SO RATHER THAN PRETENDING
        // OTHERWISE. `ModuleConfig.stepType` is a `StepType`, not a string, so a payload
        // physically cannot carry a step named "NFC_VERIFICATION" — the raw-name lookup
        // below always returns null. Writing the rule against the raw name would be
        // dead code dressed as a working check: a reader would believe the rule is
        // enforced when it is not, and the day the enum grows the constant there would
        // be no test to catch the difference.
        //
        // So the check is written against the enum CONSTANT, looked up BY NAME, and the
        // lookup is expected to fail until the contracts library grows it. When it grows
        // it, this line starts compiling against a real constant and the rule goes live
        // with no change here — and the test asserts the rule is enforced, so the day the
        // constant appears the test starts exercising it.
        violations.addAll(checkNfcRequiresIdVerification(payload));

        // THE TWO MANDATORY STEPS MUST BE ENABLED, NOT MERELY REQUIRED.
        //
        // The contract checks that BRANCH_DETAILS is required. It does not check that it is
        // ENABLED, and a required-but-disabled step is a step that never runs and can
        // never be skipped — a state no flow can be in.
        violations.addAll(checkMandatoryStepEnabled(payload,
                com.ekyc.contracts.domain.StepType.PHONE_OTP,
                "PHONE_OTP must be enabled (it is mandatory and not disableable)"));
        violations.addAll(checkMandatoryStepEnabled(payload,
                com.ekyc.contracts.domain.StepType.BRANCH_DETAILS,
                "BRANCH_DETAILS must be enabled (mandatory for every application)"));

        return violations;
    }

    /**
     * The violations for a mandatory step that is not enabled.
     *
     * @param payload  the payload
     * @param stepType the step
     * @param message  the message
     * @return the violations found
     */
    private List<String> checkMandatoryStepEnabled(ConfigVersionPayload payload,
            com.ekyc.contracts.domain.StepType stepType, String message) {

        ModuleConfig module = payload.moduleFor(stepType);
        if (module == null) {
            // "not configured at all" is already reported by the contract's own floor check.
            return List.of();
        }
        if (module.enabled()) {
            return List.of();
        }
        return List.of(stepType + ": " + message);
    }

    /**
     * A violation for a step that FACE_MATCH needs but does not have.
     *
     * <p><strong>THIS COLLECTS, IT DOES NOT THROW.</strong> The task requires a field-level
     * validation error naming the offending step and the rule it broke, so that "the client
     * must be able to fix the config from the message alone". A throw here would escape the
     * violation list and surface as a 500 — the operator would get "internal server error"
     * instead of the sentence telling them which step to turn on. So every rule contributes
     * to the same list, and the caller decides what to do with the list as a whole.
     *
     * @param payload  the payload
     * @param stepType the step FACE_MATCH needs
     * @param message  the message
     * @return the violations found — empty when the step is present and enabled
     */
    private List<String> requireEnabled(ConfigVersionPayload payload,
            com.ekyc.contracts.domain.StepType stepType, String message) {

        ModuleConfig module = payload.moduleFor(stepType);
        if (module == null) {
            // "not configured at all" is a different problem from "configured but turned
            // off", and the message says which one it is — because the fix differs: one
            // needs the step added, the other needs it enabled.
            return List.of(stepType + ": " + message + " (the step is not configured at all)");
        }
        if (module.enabled()) {
            return List.of();
        }
        return List.of(stepType + ": " + message);
    }

    /**
     * The violations for NFC_VERIFICATION without ID_VERIFICATION.
     *
     * <p><strong>THE STEP IS LOOKED UP BY ITS NAME, NOT BY A CONSTANT, BECAUSE THE
     * CONSTANT DOES NOT EXIST YET.</strong> {@code StepType} has no {@code NFC_VERIFICATION}
     * in this version of the contracts library, and the task's rule still has to be written
     * down so it goes live the moment the constant appears.
     *
     * <p>The lookup is by name against the enum's own values, so:
     *
     * <ul>
     *   <li>Today it finds nothing, and the rule contributes no violation — which is
     *       correct, because no payload can carry the step.</li>
     *   <li>When the contracts library grows the constant, this finds it, and the rule goes
     *       live with no change here.</li>
     * </ul>
     *
     * <p>Writing it as a constant reference instead would not compile today, and writing it
     * as a raw string over the module list would be dead code that LOOKS alive — the exact
     * failure mode this comment exists to prevent.
     *
     * @param payload the payload
     * @return the violations found
     */
    private List<String> checkNfcRequiresIdVerification(ConfigVersionPayload payload) {

        com.ekyc.contracts.domain.StepType nfc = stepTypeNamed("NFC_VERIFICATION");
        if (nfc == null) {
            // The enum does not have the constant yet, so no payload can carry the step.
            return List.of();
        }

        ModuleConfig module = payload.moduleFor(nfc);
        if (module == null || !module.enabled()) {
            return List.of();
        }

        ModuleConfig idVerification =
                payload.moduleFor(com.ekyc.contracts.domain.StepType.ID_VERIFICATION);

        if (idVerification != null && idVerification.enabled()) {
            return List.of();
        }

        return List.of("NFC_VERIFICATION: NFC_VERIFICATION is enabled but "
                + "ID_VERIFICATION is not — an NFC verification reads the document, so it "
                + "needs the document step to have run");
    }

    /**
     * The step type with this name, or null when the enum does not have it.
     *
     * @param name the step's name
     * @return the constant, or null
     */
    private com.ekyc.contracts.domain.StepType stepTypeNamed(String name) {
        for (com.ekyc.contracts.domain.StepType stepType
                : com.ekyc.contracts.domain.StepType.values()) {
            if (stepType.name().equals(name)) {
                return stepType;
            }
        }
        return null;
    }

    /**
     * The next version number for this tenant.
     *
     * <p><strong>PER TENANT, NOT GLOBAL.</strong> Two banks each start at version 1, and
     * neither has a version 2. A global sequence would make "version 3" meaningless to an
     * operator looking at a particular bank's history.
     *
     * @param clientId the tenant
     * @return the next version number
     */
    private int nextVersionNumber(UUID clientId) {
        Integer highest = clientJdbcTemplate.queryForObject("""
                SELECT COALESCE(MAX(version), 0)
                FROM client.config_versions
                WHERE client_id = ?
                """, Integer.class, clientId);
        return (highest == null ? 0 : highest) + 1;
    }

    /**
     * Reads one version.
     *
     * @param clientId  the tenant
     * @param versionId the version
     * @return the version, or null
     */
    private ConfigVersion readVersion(UUID clientId, UUID versionId) {
        List<ConfigVersionRow> rows = clientJdbcTemplate.query("""
                SELECT id, client_id, version, status, payload::text, published_at,
                       published_by, created_at, created_by
                FROM client.config_versions
                WHERE id = ? AND client_id = ?
                """, (resultSet, rowNum) -> new ConfigVersionRow(
                        resultSet.getObject("id", UUID.class),
                        resultSet.getObject("client_id", UUID.class),
                        resultSet.getInt("version"),
                        resultSet.getString("status"),
                        resultSet.getString("payload"),
                        toInstant(resultSet.getTimestamp("published_at")),
                        resultSet.getObject("published_by", UUID.class),
                        toInstant(resultSet.getTimestamp("created_at")),
                        resultSet.getObject("created_by", UUID.class)),
                versionId, clientId);

        if (rows.isEmpty()) {
            return null;
        }

        ConfigVersionRow row = rows.get(0);
        return new ConfigVersion(row.id(), row.clientId(), row.version(), row.status(),
                parsePayload(row.payload()), row.publishedAt(), row.publishedBy(),
                row.createdAt(), row.createdBy());
    }

    /**
     * Writes the relational module rows from the payload.
     *
     * @param clientId the tenant
     * @param versionId the configuration version
     * @param payload   the payload
     */
    private void writeModuleConfig(UUID clientId, UUID versionId,
            ConfigVersionPayload payload) {

        for (ModuleConfig module : payload.modules()) {
            clientJdbcTemplate.update("""
                    INSERT INTO client.module_config
                        (client_id, config_version_id, step_type, enabled, required,
                         position, depends_on, failure_policy)
                    VALUES (?, ?, ?, ?, ?, ?, ?::jsonb, ?)
                    """,
                    clientId,
                    versionId,
                    module.stepType().name(),
                    module.enabled(),
                    module.required(),
                    module.position() == null ? 0 : module.position(),
                    toJson(module.dependsOn().stream().map(Enum::name).toList()),
                    platformFailurePolicy(module));
        }
    }

    /**
     * The failure policy, in the PLATFORM's vocabulary.
     *
     * <p><strong>WHY THIS TRANSLATION EXISTS.</strong> There are two vocabularies for the
     * same decision, and they do not share a single name. The contract's
     * {@code FailurePolicy} says what the CUSTOMER may do — {@code RETRY}, {@code ABANDON},
     * {@code SKIP}. The column's check constraint says what the PLATFORM does with the step —
     * {@code HALT}, {@code CONTINUE}, {@code MANUAL_REVIEW}. A column that "decides nothing
     * while looking like a decision" is what the constraint is there to prevent, so the two
     * must be translated rather than copied.
     *
     * <p><strong>THE MAPPING IS NOT A SYNONYM LIST — IT IS A LOSSY ONE, AND THAT IS
     * DELIBERATE.</strong> The three contract policies map onto three platform outcomes:
     *
     * <ul>
     *   <li>{@code RETRY} → {@code HALT}. The customer tries again; until they succeed or
     *       exhaust their attempts, the flow stops here.</li>
     *   <li>{@code ABANDON} → {@code HALT}. The journey cannot continue on this path — the
     *       session ends rather than skipping forward.</li>
     *   <li>{@code SKIP} → {@code CONTINUE}. The step does not block the flow; it is treated
     *       as not completed.</li>
     * </ul>
     *
     * <p>{@code MANUAL_REVIEW} has NO contract counterpart, because it is a platform
     * decision — a step whose failure goes to a maker rather than stopping the customer.
     * It cannot be produced by this translation; it is set by the platform's own tooling.
     *
     * <p><strong>WHY AN UNRECOGNISED POLICY BECOMES NULL AND NOT AN ERROR.</strong> The
     * policy on the wire is a free-form string, so a configuration from a later release can
     * carry a policy this version has never heard of. The contract's own lookup returns
     * null for such a policy rather than throwing, because a lookup that threw would turn
     * "a policy I do not recognise" into a crash in the middle of publishing. And null in
     * the column means "use the platform default", which is a safe reading: the platform
     * decides what an unknown policy means, and the default is the conservative one.
     *
     * <p><strong>WHY A NULL STAYS NULL.</strong> A null policy means "use the platform
     * default", which the column's own comment explains is DERIVED from {@code required}:
     * {@code HALT} for a required step and {@code CONTINUE} for an optional one. Storing
     * the derived value instead would let the column and the flag disagree — a row saying
     * {@code required=true} and {@code failure_policy='CONTINUE'} would be a customer whose
     * identity check could be skipped by a failing step, and nothing in the schema would
     * object. So the null is written as a null.
     *
     * @param module the module
     * @return the platform's vocabulary, or null for the platform default
     */
    private static String platformFailurePolicy(ModuleConfig module) {
        com.ekyc.contracts.config.ModuleConfig.FailurePolicy policy =
                module.failurePolicyOrNull();
        if (policy == null) {
            return null;
        }
        return switch (policy) {
            case RETRY -> "HALT";
            case ABANDON -> "HALT";
            case SKIP -> "CONTINUE";
        };
    }

    /**
     * Serialises a string list for the jsonb column.
     *
     * <p>The dependency list is stored as jsonb, and the same rule the webhook's event list
     * follows applies here: it belongs to ONE row, is always read as a whole, and is never
     * queried across rows.
     *
     * @param values the values
     * @return the JSON text
     */
    private String toJson(List<String> values) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(values);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The dependency list could not be serialised. It came from a validated "
                            + "record, so this is a defect, not bad input.", exception);
        }
    }

    /**
     * Serialises the payload for the jsonb column.
     *
     * @param payload the payload
     * @return the JSON text
     */
    private String toJson(ConfigVersionPayload payload) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(payload);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The config payload could not be serialised. It came from a validated "
                            + "record, so this is a defect, not bad input.", exception);
        }
    }

    /**
     * Parses the payload back from the jsonb column.
     *
     * @param json the JSON text
     * @return the payload
     */
    private ConfigVersionPayload parsePayload(String json) {
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .readValue(json, ConfigVersionPayload.class);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new IllegalStateException(
                    "The stored config payload could not be parsed. It was written by this "
                            + "service, so this is a defect, not bad data.", exception);
        }
    }

    private static Instant toInstant(java.sql.Timestamp timestamp) {
        return timestamp == null ? null : timestamp.toInstant();
    }

    /**
     * A row as it comes out of the database.
     *
     * <p>Separate from {@link ConfigVersion} because the payload is a string in the database
     * and an object in the domain, and the row is where the conversion happens.
     */
    private record ConfigVersionRow(
            UUID id,
            UUID clientId,
            int version,
            String status,
            String payload,
            Instant publishedAt,
            UUID publishedBy,
            Instant createdAt,
            UUID createdBy) {
    }
}
