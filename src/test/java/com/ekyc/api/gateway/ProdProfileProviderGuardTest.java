package com.ekyc.api.gateway;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.boot.test.context.ConfigDataApplicationContextInitializer;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.context.annotation.Configuration;
import org.springframework.context.annotation.Import;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.StandardEnvironment;

/**
 * Proves the prod profile refuses to start with a mock or open-source provider.
 *
 * <p><strong>WHY THIS TEST IS A UNIT TEST AND NOT AN INTEGRATION TEST.</strong> The guard
 * reads configuration and refuses a context. Neither needs a database, a broker or Docker.
 * This runs in {@code ./mvnw clean test} in well under a second — which is where a guard
 * regression should be caught. A guard that is only exercised in the slow integration
 * profile is a guard that is not exercised at all, because nobody waits thirty seconds to
 * check whether a refusal still refuses.
 *
 * <p><strong>WHY IT LOADS THE REAL PROFILE FILES.</strong> The runner is initialised with
 * {@link ConfigDataApplicationContextInitializer}, so it reads the actual
 * {@code application-sandbox.yml} and {@code application-prod.yml}. A test that built its
 * own properties would prove nothing about the files — it would stay green while the YAML
 * named a mock for production.
 *
 * <p><strong>WHY THE SYSTEM ENVIRONMENT IS REMOVED.</strong> {@link StandardEnvironment}
 * includes the real process environment. A developer whose machine had
 * {@code EKYC_OCR_PROVIDER} set would see the "unresolved placeholder" assertions quietly
 * stop testing anything. The runner drops that property source, so "missing" is genuinely
 * missing on every machine.
 *
 * <p><strong>THE SYSTEM ENVIRONMENT IS ALSO WHAT MAKES THIS TEST WORTH WRITING.</strong> The
 * prod profile declares each provider as a bare placeholder, so under {@code prod} with no
 * variables set the guard must refuse. That is asserted here — it is the assertion that
 * would catch a prod deploy with the provider variables unset.
 */
class ProdProfileProviderGuardTest {

    private static final String SANDBOX = "sandbox";
    private static final String PROD = "prod";

    /**
     * The minimal application the runner boots.
     *
     * <p><strong>WHY THIS IS NOT {@code @SpringBootApplication}.</strong> The full
     * auto-configuration set opens a database connection and a Kafka producer, so the
     * runner would fail on a database — making a test about provider selection need
     * Docker, and slow enough that it stops being run.
     */
    @Configuration(proxyBeanMethods = false)
    static class ProbeApplication {
    }

    /**
     * The probe application WITH the guard.
     *
     * <p><strong>WHY IT IS IMPORTED THROUGH A {@code @Profile}-ANNOTATED CONFIGURATION
     * RATHER THAN SCANNED OR IMPORTED DIRECTLY.</strong> A plain {@code @Import} bypasses
     * the profile condition, and the guard would then run in the sandbox too — which is
     * exactly the behaviour it must NOT have, and which the sandbox assertions below would
     * (correctly) catch as a failure. Carrying the same {@code @Profile("prod")} condition
     * the real bean has makes the behaviour under test the real behaviour.
     */
    @Configuration(proxyBeanMethods = false)
    @Profile(PROD)
    @Import(ProdProfileProviderGuard.class)
    static class ProbeWithGuard {
    }

    /**
     * A provider bean that declares itself NOT production-ready.
     *
     * <p>This is the check the spec asks for, and it is the one that will still mean
     * something once the real providers land — when a bean can be marked
     * {@code productionReady = false} for a reason the configuration alone cannot express.
     */
    static class NotProductionReadyProvider implements ProviderMetadata {

        @Override
        public String name() {
            return "OSS_EMBED";
        }

        @Override
        public String modelVersion() {
            return "1.0.0";
        }

        @Override
        public boolean productionReady() {
            return false;
        }
    }

    /**
     * A provider bean that declares itself production-ready.
     */
    static class ProductionReadyProvider implements ProviderMetadata {

        @Override
        public String name() {
            return "AWS_REKOGNITION";
        }

        @Override
        public String modelVersion() {
            return "2024-01";
        }

        @Override
        public boolean productionReady() {
            return true;
        }
    }

    // -------------------------------------------------------------------------
    //  The runner
    // -------------------------------------------------------------------------

    private ApplicationContextRunner runner(String profile, String... properties) {
        return baseRunner(profile, properties).withUserConfiguration(ProbeApplication.class);
    }

    private ApplicationContextRunner runnerWithGuard(String profile, String... properties) {
        return baseRunner(profile, properties)
                .withUserConfiguration(ProbeApplication.class)
                .withUserConfiguration(ProbeWithGuard.class);
    }

    private ApplicationContextRunner baseRunner(String profile, String... properties) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withPropertyValues(prependProfile(profile, properties));
    }

    private static String[] prependProfile(String profile, String... properties) {
        String[] all = new String[properties.length + 1];
        all[0] = "spring.profiles.active=" + profile;
        System.arraycopy(properties, 0, all, 1, properties.length);
        return all;
    }

    /**
     * The provider names a production deploy sets. Every one of the six capabilities has
     * a real vendor behind it, so the guard has nothing to complain about.
     */
    private static String[] productionProviders() {
        return new String[] {
            "EKYC_OCR_PROVIDER=AWS_TEXTRACT",
            "EKYC_OCR_MODEL_VERSION=1.0",
            "EKYC_LIVENESS_PROVIDER=AWS_REKOGNITION",
            "EKYC_LIVENESS_MODEL_VERSION=2024-01",
            "EKYC_FACE_PROVIDER=AWS_REKOGNITION",
            "EKYC_FACE_MODEL_VERSION=2024-01",
            "EKYC_SCREENING_PROVIDER=COMMERCIAL_SCREENING",
            "EKYC_SCREENING_MODEL_VERSION=2.1",
            "EKYC_EMAIL_PROVIDER=SES",
            "EKYC_SMS_PROVIDER=COMMERCIAL_SMS"
        };
    }

    // -------------------------------------------------------------------------
    //  The guard refuses
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("prod + a MOCK provider → the context FAILS to start")
    void prodWithAMockProviderFailsToStart() {
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues("ekyc.providers.ocr.name=MOCK")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("MOCK")
                .hasStackTraceContaining("ocr");
    }

    @Test
    @DisplayName("prod + an OSS provider → the context FAILS to start")
    void prodWithAnOssProviderFailsToStart() {
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues("ekyc.providers.liveness.name=OSS_EMBED")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("OSS_EMBED")
                .hasStackTraceContaining("liveness");
    }

    @Test
    @DisplayName("prod + a MAILPIT email provider → the context FAILS to start")
    void prodWithAMailpitProviderFailsToStart() {
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues("ekyc.providers.email.name=MAILPIT")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("MAILPIT")
                .hasStackTraceContaining("email");
    }

    @Test
    @DisplayName("prod + a provider bean with productionReady=false → the context FAILS")
    void prodWithANotProductionReadyBeanFailsToStart() {
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withBean("notReadyProvider", NotProductionReadyProvider.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("notReadyProvider")
                .hasStackTraceContaining("productionReady=false");
    }

    @Test
    @DisplayName("prod with the provider variables UNSET → the context FAILS")
    void prodWithTheProviderVariablesUnsetFailsToStart() {
        // The prod profile declares each provider name as a bare placeholder. An unset
        // variable must NOT start the context: the platform would otherwise have no
        // provider for that capability at all, and something else would be used in its
        // place.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("unresolved placeholder");
    }

    @Test
    @DisplayName("prod + a capability with NO provider configured → the context FAILS")
    void prodWithACapabilityUnconfiguredFailsToStart() {
        // Every capability must be configured. An absent capability is as dangerous as a
        // mock one — the platform has a code path for it, and something will be used in
        // its place.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withPropertyValues("ekyc.providers.sms.name=")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .hasStackTraceContaining("'sms' provider");
    }

    // -------------------------------------------------------------------------
    //  The guard permits
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("prod + only production providers → the context STARTS")
    void prodWithOnlyProductionProvidersStarts() {
        runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("prod + a production-ready provider BEAN → the context STARTS")
    void prodWithAProductionReadyBeanStarts() {
        runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withBean("readyProvider", ProductionReadyProvider.class)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("sandbox + a MOCK provider → the context STARTS")
    void sandboxWithAMockProviderStarts() {
        // The sandbox is where mocks BELONG. A guard that fired here would stop every
        // developer from running the API locally.
        runnerWithGuard(SANDBOX)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("sandbox + a not-production-ready provider BEAN → the context STARTS")
    void sandboxWithANotProductionReadyBeanStarts() {
        runnerWithGuard(SANDBOX)
                .withBean("notReadyProvider", NotProductionReadyProvider.class)
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("no profile at all → the context STARTS (the guard is prod-only)")
    void noProfileStarts() {
        // The no-profile context is the one the existing integration tests boot. If the
        // guard were not profile-scoped, every one of them would fail.
        runnerWithGuard("")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("the guard is not even REGISTERED outside prod")
    void theGuardIsNotRegisteredOutsideProd() {
        runnerWithGuard(SANDBOX)
                .run(context -> assertThat(context)
                        .doesNotHaveBean(ProdProfileProviderGuard.class));
    }
}
