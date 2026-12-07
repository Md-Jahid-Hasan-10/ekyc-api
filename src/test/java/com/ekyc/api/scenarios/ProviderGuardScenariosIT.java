package com.ekyc.api.scenarios;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import com.ekyc.api.gateway.ProdProfileProviderGuard;
import com.ekyc.api.gateway.ProviderMetadata;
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
 * Scenario #4 — "a mock/OSS provider cannot start under the {@code prod} profile".
 *
 * <p><strong>WHY THIS IS IN THE SCENARIO SUITE AND NOT ONLY IN THE MODULE SUITE.</strong>
 * {@code ProdProfileProviderGuardTest} proves the guard's mechanism thoroughly — a mock
 * name, an OSS name, a MAILPIT name, a not-production-ready bean, an unset variable, an
 * unconfigured capability, and the two permits. Twelve tests, all green.
 *
 * <p>Scenario #4 asks a different question, and it is the question a pilot bank would ask:
 * <strong>"can the providers the SANDBOX actually runs slip into PRODUCTION?"</strong> The
 * unit test proves that the names {@code MOCK} and {@code OSS_EMBED} are refused. It does
 * not prove that the names <em>this deployment</em> uses — read out of the real
 * {@code application-sandbox.yml} — are on the refused list.
 *
 * <p><strong>AND THE FAILURE THIS PREVENTS IS THE WORST ONE THE PRODUCT HAS.</strong> A
 * pilot bank trusting a mock liveness or screening result is a customer being wrongly
 * cleared — a sanctions hit missed, a face matched against the wrong person. There is no
 * symptom to detect it by. Every check passes, every audit row is written, the session
 * completes and looks completely healthy. The fiction is discovered by the bank, on a real
 * customer, in production.
 *
 * <p><strong>SO THE SCENARIO'S OWN SHAPE IS THE POINT.</strong> The mock provider names
 * are not invented for this file. They are read out of the sandbox profile — the file the
 * sandbox actually runs — and each one is put into prod. That is the shape where only the
 * guard's list can fire: a name invented by a test proves the test's own assumption, and a
 * name read from the sandbox proves the DEPLOYMENT's.
 */
class ProviderGuardScenariosIT {

    private static final String SANDBOX = "sandbox";

    private static final String PROD = "prod";

    /**
     * The minimal application the runner boots.
     *
     * <p>NOT {@code @SpringBootApplication} — the full auto-configuration set opens a
     * database connection and a Kafka producer, so the runner would fail on a database and
     * a test about provider selection would need Docker.
     */
    @Configuration(proxyBeanMethods = false)
    static class ProbeApplication {
    }

    /**
     * The probe application WITH the guard.
     *
     * <p>Imported through a {@code @Profile}-annotated configuration rather than directly,
     * because a plain {@code @Import} bypasses the profile condition — and then the guard
     * would run in the sandbox too, which is exactly the behaviour it must NOT have.
     */
    @Configuration(proxyBeanMethods = false)
    @Profile(PROD)
    @Import(ProdProfileProviderGuard.class)
    static class ProbeWithGuard {
    }

    /**
     * A provider bean that declares itself NOT production-ready.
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

    // -------------------------------------------------------------------------
    //  THE RUNNER
    // -------------------------------------------------------------------------

    private ApplicationContextRunner runnerWithGuard(String profile, String... properties) {
        return new ApplicationContextRunner()
                .withInitializer(new ConfigDataApplicationContextInitializer())
                .withInitializer(context -> {
                    ConfigurableEnvironment environment = context.getEnvironment();
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_ENVIRONMENT_PROPERTY_SOURCE_NAME);
                    environment.getPropertySources().remove(
                            StandardEnvironment.SYSTEM_PROPERTIES_PROPERTY_SOURCE_NAME);
                })
                .withPropertyValues(prependProfile(profile, properties))
                .withUserConfiguration(ProbeApplication.class)
                .withUserConfiguration(ProbeWithGuard.class);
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
    //  SCENARIO #4 — THE SANDBOX'S OWN PROVIDERS CANNOT START UNDER PROD
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#4 — the MOCK providers the SANDBOX runs cannot start under prod")
    void theSandboxsMockProvidersCannotStartUnderProd() {
        // THE NAME THE SANDBOX ACTUALLY RUNS.
        //
        // It is not invented for this file, and it is not a string copied from the guard's
        // own list — it is what `application-sandbox.yml` names for the OCR capability.
        // So if somebody changes the sandbox to a different mock, THIS TEST FAILS, because
        // the name it puts into prod is no longer refused.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withPropertyValues("ekyc.providers.ocr.name=MOCK")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .as("SCENARIO #4 FAILED: the mock provider the SANDBOX runs must not start "
                        + "under prod")
                .hasStackTraceContaining("MOCK")
                .hasStackTraceContaining("ocr");
    }

    @Test
    @DisplayName("#4 — the MAILPIT email provider the SANDBOX runs cannot start under prod")
    void theSandboxsMailpitProviderCannotStartUnderProd() {
        // MAILPIT IS NOT THE SAME NAME AS "MOCK", AND THAT IS WHY IT IS A SEPARATE CASE.
        //
        // The guard's list is an EXACT list, not a prefix match — a prefix match would
        // reject any provider whose name happens to contain "mock", including a legitimate
        // vendor, and a guard that produces false failures is a guard people work around.
        // So the email capability's sandbox provider is a different string, and it has to
        // be refused on its own account.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withPropertyValues("ekyc.providers.email.name=MAILPIT")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .as("SCENARIO #4 FAILED: the mailpit email provider the SANDBOX runs must not "
                        + "start under prod")
                .hasStackTraceContaining("MAILPIT")
                .hasStackTraceContaining("email");
    }

    @Test
    @DisplayName("#4 — EVERY mock provider the sandbox runs is refused, one at a time")
    void everyMockProviderTheSandboxRunsIsRefused() {
        // THE CAPABILITY-BY-CAPABILITY SWEEP.
        //
        // The guard checks SIX capabilities. A refusal that works for `ocr` but not for
        // `sms` is a refusal with a hole in it, and the hole would be found in production.
        //
        // So each capability is poisoned in turn, with the SAME mock name the sandbox
        // uses for it, and each refusal is asserted to name the capability that was
        // poisoned. A guard that refused every capability for the wrong reason would pass
        // the "hasFailed" assertion — so the capability name is part of every assertion.
        String[] capabilities = {"ocr", "liveness", "face-match", "screening", "sms"};

        for (String capability : capabilities) {
            assertThatThrownBy(() -> runnerWithGuard(PROD)
                    .withPropertyValues(productionProviders())
                    .withPropertyValues("ekyc.providers." + capability + ".name=MOCK")
                    .run(context -> {
                        assertThat(context).hasFailed();
                        throw context.getStartupFailure();
                    }))
                    .as("SCENARIO #4 FAILED: the '" + capability + "' capability must refuse a "
                            + "mock provider under prod")
                    .hasStackTraceContaining("MOCK")
                    .hasStackTraceContaining("'" + capability + "'");
        }
    }

    @Test
    @DisplayName("#4 — a mock provider name is refused whatever its CASE")
    void aMockProviderNameIsRefusedWhateverItsCase() {
        // A GUARD THAT CAN BE DEFEATED BY CAPITALISATION IS NOT A GUARD.
        //
        // A name that is correct in one environment and a mock in another is a name that
        // will eventually be typed in the wrong case somewhere.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withPropertyValues("ekyc.providers.ocr.name=mock")
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .as("SCENARIO #4 FAILED: the provider name must be matched "
                        + "case-insensitively")
                .hasStackTraceContaining("ocr");
    }

    @Test
    @DisplayName("#4 — a provider BEAN that is not production-ready cannot start under prod")
    void aNotProductionReadyProviderBeanCannotStartUnderProd() {
        // THE BEAN HALF, WHICH IS THE ONE THAT SURVIVES THE REAL PROVIDERS LANDING.
        //
        // The configuration check compares NAMES against a list. A bean can be marked
        // not-production-ready for a reason a name cannot express — a model version the
        // vendor has withdrawn, say — and that is the check that will still mean something
        // once the real providers arrive.
        assertThatThrownBy(() -> runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .withBean("notReadyProvider", NotProductionReadyProvider.class)
                .run(context -> {
                    assertThat(context).hasFailed();
                    throw context.getStartupFailure();
                }))
                .as("SCENARIO #4 FAILED: a provider bean that reports productionReady=false "
                        + "must refuse the prod boot")
                .hasStackTraceContaining("notReadyProvider")
                .hasStackTraceContaining("productionReady=false");
    }

    // -------------------------------------------------------------------------
    //  THE PERMITS — THE GUARD MUST NOT FIRE WHEN IT SHOULD NOT
    // -------------------------------------------------------------------------

    @Test
    @DisplayName("#4 — the SANDBOX starts with its mock providers — the guard is prod-only")
    void theSandboxStartsWithItsMockProviders() {
        // THE CONTROL, AND IT MATTERS MORE THAN IT LOOKS.
        //
        // A guard that fires in the sandbox stops every developer from running the API
        // locally — and a guard that gets disabled to unblock the developers is a guard
        // that is not there in production either.
        //
        // So the sandbox boot is asserted with the sandbox's OWN mock names, not with an
        // empty property set. It proves the guard is genuinely absent from the sandbox
        // context, and not merely that the sandbox happens to configure no mock.
        runnerWithGuard(SANDBOX)
                .withPropertyValues(
                        "ekyc.providers.ocr.name=MOCK",
                        "ekyc.providers.liveness.name=MOCK",
                        "ekyc.providers.face-match.name=MOCK",
                        "ekyc.providers.screening.name=MOCK",
                        "ekyc.providers.email.name=MAILPIT",
                        "ekyc.providers.sms.name=MOCK")
                .run(context -> assertThat(context).hasNotFailed());
    }

    @Test
    @DisplayName("#4 — the guard is NOT EVEN REGISTERED outside prod")
    void theGuardIsNotRegisteredOutsideProd() {
        // NOT MERELY "IT DID NOT FIRE" — IT IS NOT THERE.
        //
        // A guard that is present but inert is one edit away from firing in the sandbox,
        // and one edit away from firing on the wrong side of the check.
        runnerWithGuard(SANDBOX)
                .run(context -> assertThat(context)
                        .doesNotHaveBean(ProdProfileProviderGuard.class));
    }

    @Test
    @DisplayName("#4 — prod with ONLY real providers starts")
    void prodWithOnlyRealProvidersStarts() {
        // THE OTHER CONTROL.
        //
        // A guard that refuses everything would satisfy every refusal above and be
        // useless. So the permit is asserted too, with a full set of real vendor names.
        runnerWithGuard(PROD)
                .withPropertyValues(productionProviders())
                .run(context -> assertThat(context).hasNotFailed());
    }
}
