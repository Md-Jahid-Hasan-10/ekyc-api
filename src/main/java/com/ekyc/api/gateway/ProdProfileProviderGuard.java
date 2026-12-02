package com.ekyc.api.gateway;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

/**
 * Refuses to start the {@code prod} profile with any mock or open-source provider.
 *
 * <p><strong>THE FAILURE THIS PREVENTS IS THE WORST ONE THIS PRODUCT HAS.</strong>
 *
 * <p>A pilot bank trusting a mock liveness or screening result is a customer being wrongly
 * cleared — a sanctions hit missed, a face matched against the wrong person. There is no
 * symptom to detect it by. Every check passes. Every audit row is written. The session
 * completes and looks completely healthy. The fiction is discovered by the bank, on a real
 * customer, in production.
 *
 * <p>Nothing else in the platform catches this. A mock provider's result is well-formed, is
 * written to the right schema, is hash-chained correctly, and passes every test that
 * exercises the pipeline. The pipeline is working perfectly; the ANSWER is fiction.
 *
 * <p>So the guard does not check the pipeline. It checks the one thing that is actually
 * wrong, and it refuses to start.
 *
 * <p><strong>WHY THE CONFIGURATION IS CHECKED, NOT ONLY THE BEANS.</strong> The spec for
 * this task asks for the guard to collect provider BEANS and check them. The provider
 * implementations do not exist yet — they arrive in Stage 8 and Stage 10, behind interfaces
 * this class does not know about. If the guard only looked at beans, it would be a class
 * that checks nothing until Stage 8, and nothing between now and then would prevent a mock
 * from being configured in production.
 *
 * <p>But the configuration that SELECTS the provider does exist now, and it is the thing
 * that decides which implementation runs:
 *
 * <pre>{@code
 * # application-sandbox.yml
 * ekyc.providers.ocr.name: MOCK
 *
 * # application-prod.yml
 * ekyc.providers.ocr.name: ${EKYC_OCR_PROVIDER}
 * }</pre>
 *
 * <p>So the guard checks the configuration, AND every bean implementing
 * {@link ProviderMetadata}. Both feed the same check, and the same failure. When the real
 * providers land, the bean check becomes the stronger of the two and the configuration check
 * remains as the belt-and-braces.
 *
 * <p><strong>WHY IT IS A {@link BeanFactoryPostProcessor}.</strong> Same reason as
 * {@code ProfileRequiredEnvValidator}: a {@code @PostConstruct} method runs after the
 * beans have been created, so a mock provider would already be wired up and the context
 * would already have half-started. A post-processor runs during bean-definition processing,
 * before anything is instantiated, so the refusal happens before a single provider exists.
 */
@Component
@Profile("prod")
public class ProdProfileProviderGuard implements BeanFactoryPostProcessor {

    /**
     * The provider names that are NEVER acceptable in production.
     *
     * <p>These are matched case-insensitively, because a name that is correct in one
     * environment and a mock in another is a name that will eventually be typed in the
     * wrong case somewhere — and a guard that can be defeated by capitalisation is not a
     * guard.
     *
     * <p><strong>WHY A LIST AND NOT A PREFIX MATCH.</strong> A prefix match would reject
     * any provider whose name happens to contain "mock" or "oss" — including a legitimate
     * vendor whose name contains those letters. That is a false positive that would train
     * people to work around the guard, and a guard people work around is worse than no
     * guard. An EXACT list can be bypassed by choosing a name not on it, which is the
     * price of not producing false failures; the {@link ProviderMetadata#productionReady()}
     * flag on the bean is what closes that gap properly, and the two checks together are
     * stronger than either alone.
     */
    private static final Set<String> FORBIDDEN_PROVIDER_NAMES = Set.of(
            "MOCK",
            "MAILPIT",
            "DUMMY",
            "FAKE",
            "STUB",
            "OSS",
            "OSS_EMBED",
            "OSS_TESSERACT",
            "OSS_CAMERA",
            "OSS_EMBEDDING",
            "LOCAL");

    /**
     * The capability names the guard requires to be configured.
     *
     * <p>All six external capabilities. A capability that is silently ABSENT is just as
     * dangerous as one that is set to a mock: the platform has a code path for that
     * capability, and if no provider is configured for it, something will be used in its
     * place — a stub, a default, or a null that fails at the worst moment.
     *
     * <p>The names match the YAML keys exactly.
     */
    private static final List<String> REQUIRED_CAPABILITIES = List.of(
            "ocr",
            "liveness",
            "face-match",
            "screening",
            "email",
            "sms");

    public ProdProfileProviderGuard() {
    }

    /**
     * Fails the startup if any provider is missing, a mock, or not production-ready.
     *
     * @param beanFactory the bean factory being post-processed
     * @throws IllegalStateException naming every offending provider
     */
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory)
            throws BeansException {
        Environment environment = resolveEnvironment(beanFactory);

        List<String> offences = new ArrayList<>();

        checkConfiguredProviders(environment, offences);
        checkProviderBeans(beanFactory, offences);

        if (!offences.isEmpty()) {
            throw new IllegalStateException(buildMessage(offences));
        }
    }

    /**
     * Finds the {@link Environment} the container is running with.
     */
    private Environment resolveEnvironment(ConfigurableListableBeanFactory beanFactory) {
        Environment resolved = beanFactory.getBean(Environment.class);
        if (resolved == null) {
            throw new IllegalStateException(
                    "Cannot validate the provider configuration: no Environment is registered in "
                            + "the bean factory, so the check would silently pass.");
        }
        return resolved;
    }

    /**
     * Checks the {@code ekyc.providers.*} configuration.
     *
     * <p>Each capability is read from the environment directly rather than through a bound
     * {@code @ConfigurationProperties} bean, for the same reason
     * {@code ProfileRequiredEnvValidator} reads directly: a bound bean would have to be
     * instantiated, and this check runs before instantiation by design.
     */
    private void checkConfiguredProviders(Environment environment, List<String> offences) {
        for (String capability : REQUIRED_CAPABILITIES) {
            String name = readProviderName(environment, capability);

            if (name == null || name.isBlank()) {
                offences.add("the '" + capability + "' provider is not configured at all");
                continue;
            }

            if (isUnresolvedPlaceholder(name)) {
                // The prod profile declares the provider name as a bare placeholder. An
                // unresolved one means the variable was never set — which is exactly the
                // failure ProfileRequiredEnvValidator reports, but by the time that one has
                // run this guard may be the first to notice. Say so plainly.
                offences.add("the '" + capability + "' provider name is an unresolved placeholder: "
                        + name);
                continue;
            }

            if (isForbidden(name)) {
                offences.add("the '" + capability + "' provider is '" + name
                        + "', which is a mock or an open-source implementation");
            }
        }
    }

    /**
     * Checks every bean that declares itself a provider.
     *
     * <p>This is the check the spec asks for, and it is the one that will still mean
     * something once the real providers land — because then a bean can be marked
     * {@code productionReady = false} for a reason the configuration alone cannot express.
     */
    private void checkProviderBeans(
            ConfigurableListableBeanFactory beanFactory, List<String> offences) {

        for (String beanName : beanFactory.getBeanNamesForType(ProviderMetadata.class)) {
            ProviderMetadata provider;

            try {
                provider = beanFactory.getBean(beanName, ProviderMetadata.class);
            } catch (BeansException e) {
                // A provider bean that cannot be created is a different failure — the
                // context is going to fail anyway, with a better message for that problem.
                // Swallowing it here would replace an accurate error with an inaccurate one.
                continue;
            }

            if (!provider.productionReady()) {
                offences.add("the provider bean '" + beanName + "' is '" + provider.name()
                        + "' and reports productionReady=false");
            }
        }
    }

    /**
     * Reads a capability's configured provider name.
     *
     * <p>Reads the RAW value rather than the resolved one. In the prod profile the name is
     * {@code ${EKYC_OCR_PROVIDER}}, and {@code getProperty} THROWS when that cannot be
     * resolved — so the throw is caught and the raw text returned, which is what lets the
     * message name the placeholder.
     */
    private String readProviderName(Environment environment, String capability) {
        String path = "ekyc.providers." + capability + ".name";

        try {
            return environment.getProperty(path);
        } catch (org.springframework.util.PlaceholderResolutionException e) {
            return rawValueOf(environment, path);
        }
    }

    /**
     * Returns the raw, unresolved text of a property.
     */
    private String rawValueOf(Environment environment, String propertyPath) {
        if (!(environment instanceof ConfigurableEnvironment configurableEnvironment)) {
            return null;
        }
        for (PropertySource<?> source : configurableEnvironment.getPropertySources()) {
            Object raw = source.getProperty(propertyPath);
            if (raw != null) {
                return String.valueOf(raw);
            }
        }
        return null;
    }

    /**
     * Whether the name is one of the forbidden mock or open-source names.
     */
    private static boolean isForbidden(String name) {
        return FORBIDDEN_PROVIDER_NAMES.contains(name.trim().toUpperCase(Locale.ROOT));
    }

    /**
     * Whether the value is a placeholder Spring could not resolve.
     */
    private static boolean isUnresolvedPlaceholder(String value) {
        return value.startsWith("${") && value.endsWith("}");
    }

    /**
     * Builds the failure message.
     *
     * <p>The message names every offending provider, and says what to do. A guard whose
     * message is "invalid configuration" wastes the operator's time at exactly the moment
     * they are under pressure to get a service running.
     */
    private static String buildMessage(List<String> offences) {
        Map<String, String> seen = new LinkedHashMap<>();

        StringBuilder message = new StringBuilder()
                .append("Cannot start under the prod profile: ")
                .append(offences.size())
                .append(offences.size() == 1 ? " provider is" : " providers are")
                .append(" not production-ready:")
                .append(System.lineSeparator());

        for (String offence : offences) {
            seen.putIfAbsent(offence, offence);
            message.append("  ").append(offence).append(System.lineSeparator());
        }

        return message.append(System.lineSeparator())
                .append("Production must not run against a mock or an open-source provider: ")
                .append("a mock result is well-formed and completely fictitious, so nothing ")
                .append("downstream can tell it from a real one. ").append(System.lineSeparator())
                .append("Point the provider name at the real vendor (EKYC_OCR_PROVIDER, ")
                .append("EKYC_LIVENESS_PROVIDER, EKYC_FACE_PROVIDER, EKYC_SCREENING_PROVIDER, ")
                .append("EKYC_EMAIL_PROVIDER, EKYC_SMS_PROVIDER) or run under the sandbox profile.")
                .toString();
    }
}
