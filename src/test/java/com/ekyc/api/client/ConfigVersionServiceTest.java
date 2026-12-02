package com.ekyc.api.client;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

import com.ekyc.contracts.config.ConfigVersionPayload;
import com.ekyc.contracts.config.ModuleConfig;
import com.ekyc.contracts.domain.StepType;
import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.extension.ExtendWith;
import org.mockito.Mock;
import org.mockito.junit.jupiter.MockitoExtension;
import org.mockito.junit.jupiter.MockitoSettings;
import org.mockito.quality.Strictness;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The publish validation — the rules that decide whether a config may go live.
 *
 * <p><strong>WHAT THIS TEST GUARDS, AND WHY IT IS THE MOST IMPORTANT TEST IN THE
 * MODULE.</strong>
 *
 * <p>The task's requirement is unusually specific: "Return a clear, field-level validation
 * error naming the offending step and the rule it broke. The client must be able to fix the
 * config from the message alone."
 *
 * <p>That sentence contains two separable claims, and they are tested separately:
 *
 * <ol>
 *   <li><strong>The rule is ENFORCED</strong> — a config that breaks it is refused.</li>
 *   <li><strong>The message is USABLE</strong> — it names the step and the rule, so the
 *       config can be fixed without reading the source.</li>
 * </ol>
 *
 * <p>A test that only asserted the first would pass on a validator that threw
 * {@code IllegalArgumentException("invalid")} — which is exactly the defect this module
 * was written to avoid, and which was actually present: the FACE_MATCH rule threw an
 * {@code IllegalStateException} instead of collecting its violation, so it surfaced as a
 * 500 rather than a 422 with the message. So the assertions below check the MESSAGE, not
 * just the refusal.
 *
 * <p><strong>THE UNIT TEST PROVES THE RULES; THE INTEGRATION TEST PROVES THE
 * TRANSACTION.</strong> The publish's atomicity — archive, publish, rewrite, audit,
 * commit, all or nothing — cannot be proven with a mocked database. That is
 * {@code ClientModuleIT}'s job.
 */
@ExtendWith(MockitoExtension.class)
@MockitoSettings(strictness = Strictness.LENIENT)
class ConfigVersionServiceTest {

    @Mock
    private JdbcTemplate clientJdbcTemplate;

    private ConfigVersionService service;

    @BeforeEach
    void setUp() {
        // The REAL scope with the DATABASE replaced. The transaction template executes the
        // work without opening a connection, so the tenant setting still happens and the
        // ThreadLocal is still managed — the test asserts on real behaviour, and only the
        // database is fake.
        ClientTenantScope tenantScope = new ClientTenantScope(clientJdbcTemplate,
                gatewayProperties(),
                new org.springframework.transaction.support.TransactionOperations() {
                    @Override
                    public <T> T execute(
                            org.springframework.transaction.support.TransactionCallback<T> callback) {
                        return callback.doInTransaction(null);
                    }
                });

        service = new ConfigVersionService(clientJdbcTemplate, tenantScope,
                mock(ClientAuditService.class));
    }

    private com.ekyc.api.gateway.GatewayProperties gatewayProperties() {
        com.ekyc.api.gateway.GatewayProperties properties =
                new com.ekyc.api.gateway.GatewayProperties();
        properties.setEnvironment(com.ekyc.contracts.envelope.Environment.SANDBOX);
        return properties;
    }

    // -------------------------------------------------------------------------
    //  A config that is fine
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A sound config is accepted")
    void soundConfigIsAccepted() {
        ConfigVersionPayload payload = soundPayload();

        // No exception is the assertion. The draft is written, and the write is asserted
        // through the mock rather than through the return value because the row's id is
        // generated.
        service.createDraft(java.util.UUID.randomUUID(),
                new com.ekyc.api.client.model.ClientRequests.CreateConfigVersion(payload),
                java.util.UUID.randomUUID());

        org.mockito.Mockito.verify(clientJdbcTemplate).update(
                org.mockito.ArgumentMatchers.contains("INSERT INTO client.config_versions"),
                any(Object[].class));
    }

    // -------------------------------------------------------------------------
    //  FACE_MATCH
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("FACE_MATCH without LIVENESS is refused, and the message names both "
            + "the step and the rule")
    void faceMatchWithoutLivenessIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>(soundModules());
        modules.add(ModuleConfig.enabled(StepType.FACE_MATCH, 3));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class)
                .hasMessageContaining("LIVENESS")
                .hasMessageContaining("FACE_MATCH")
                .hasMessageContaining("live face");
    }

    @Test
    @DisplayName("FACE_MATCH without ID_VERIFICATION is refused, and the message names "
            + "the rule")
    void faceMatchWithoutIdVerificationIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.LIVENESS, 1));
        modules.add(ModuleConfig.enabled(StepType.FACE_MATCH, 2));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 3));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class)
                .hasMessageContaining("ID_VERIFICATION")
                .hasMessageContaining("FACE_MATCH");
    }

    @Test
    @DisplayName("FACE_MATCH with LIVENESS and ID_VERIFICATION is accepted")
    void faceMatchWithItsDependenciesIsAccepted() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.LIVENESS, 1));
        modules.add(ModuleConfig.enabled(StepType.ID_VERIFICATION, 2));
        modules.add(ModuleConfig.enabled(StepType.FACE_MATCH, 3));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 4));

        createDraft(modules);
    }

    @Test
    @DisplayName("A DISABLED FACE_MATCH does not require LIVENESS")
    void disabledFaceMatchNeedsNothing() {
        List<ModuleConfig> modules = new ArrayList<>(soundModules());
        modules.add(ModuleConfig.disabled(StepType.FACE_MATCH, 3));

        createDraft(modules);
    }

    // -------------------------------------------------------------------------
    //  The mandatory steps
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A DISABLED PHONE_OTP is refused — a mandatory step must be ENABLED, "
            + "not merely required")
    void disabledPhoneOtpIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.disabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 1));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class)
                .hasMessageContaining("PHONE_OTP")
                .hasMessageContaining("not disableable");
    }

    @Test
    @DisplayName("A DISABLED BRANCH_DETAILS is refused")
    void disabledBranchDetailsIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.disabled(StepType.BRANCH_DETAILS, 1));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class)
                .hasMessageContaining("BRANCH_DETAILS")
                .hasMessageContaining("mandatory for every application");
    }

    // -------------------------------------------------------------------------
    //  Every violation at once
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("EVERY violation comes back, not just the first")
    void everyViolationIsReported() {
        // FACE_MATCH without LIVENESS, and BRANCH_DETAILS disabled — two independent
        // problems. The task says the client must be able to fix the config from the
        // message alone, and a client fixing one problem per round trip on a config with
        // two problems is a client that gives up.
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.FACE_MATCH, 1));
        modules.add(ModuleConfig.disabled(StepType.BRANCH_DETAILS, 2));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class)
                .satisfies(thrown -> {
                    List<String> violations =
                            ((ClientExceptions.InvalidConfigPayload) thrown).violations();
                    assertThat(violations).hasSizeGreaterThanOrEqualTo(2);
                    assertThat(violations.toString())
                            .contains("LIVENESS")
                            .contains("BRANCH_DETAILS");
                });
    }

    // -------------------------------------------------------------------------
    //  The contract's own rules still apply
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("A dependency cycle is refused — the contract's rule still runs")
    void dependencyCycleIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.withDependencies(StepType.LIVENESS, true, 1,
                List.of(StepType.FACE_MATCH)));
        modules.add(ModuleConfig.withDependencies(StepType.FACE_MATCH, true, 2,
                List.of(StepType.LIVENESS)));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 3));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class);
    }

    @Test
    @DisplayName("A dependency on a DISABLED step is refused")
    void dependencyOnDisabledStepIsRefused() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.disabled(StepType.LIVENESS, 1));
        modules.add(ModuleConfig.withDependencies(StepType.FACE_MATCH, true, 2,
                List.of(StepType.LIVENESS)));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 3));

        assertThatThrownBy(() -> createDraft(modules))
                .isInstanceOf(ClientExceptions.InvalidConfigPayload.class);
    }

    // -------------------------------------------------------------------------
    //  Helpers
    // -------------------------------------------------------------------------

    /**
     * Creates a draft and lets any validation failure propagate.
     */
    private void createDraft(List<ModuleConfig> modules) {
        ConfigVersionPayload payload = new ConfigVersionPayload(1, modules, null, null);

        service.createDraft(java.util.UUID.randomUUID(),
                new com.ekyc.api.client.model.ClientRequests.CreateConfigVersion(payload),
                java.util.UUID.randomUUID());
    }

    /**
     * A config with the two mandatory steps and nothing else.
     */
    private List<ModuleConfig> soundModules() {
        List<ModuleConfig> modules = new ArrayList<>();
        modules.add(ModuleConfig.enabled(StepType.PHONE_OTP, 0));
        modules.add(ModuleConfig.enabled(StepType.BRANCH_DETAILS, 1));
        return modules;
    }

    private ConfigVersionPayload soundPayload() {
        return new ConfigVersionPayload(1, soundModules(), null, null);
    }
}
