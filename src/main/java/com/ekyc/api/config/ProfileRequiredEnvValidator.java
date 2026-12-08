package com.ekyc.api.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;

/**
 * Refuses to start the {@code prod} profile when an environment variable it depends on is
 * missing.
 *
 * <p><strong>WHY THIS CLASS EXISTS — A MEASURED FAILURE, NOT A HYPOTHESIS.</strong>
 *
 * <p>The production profile declares its hosts as bare placeholders:
 *
 * <pre>{@code
 * url: ${EKYC_DB_URL}
 * }</pre>
 *
 * The reasonable expectation is that an unset variable stops the application. It does not.
 * Measured against Spring Boot 3.5.16:
 *
 * <table border="1">
 *   <caption>What happens when the variable is absent</caption>
 *   <tr><th>Access path</th><th>Result</th></tr>
 *   <tr><td>Context startup</td><td><strong>succeeds</strong> — no failure at all</td></tr>
 *   <tr><td>{@code @ConfigurationProperties} binding</td>
 *       <td>binds the <strong>literal string</strong> {@code "${EKYC_DB_URL}"}</td></tr>
 *   <tr><td>{@code Environment.getProperty(...)}</td>
 *       <td>throws {@code PlaceholderResolutionException}</td></tr>
 * </table>
 *
 * <p>So a production deploy with a missing {@code EKYC_DB_URL} would <strong>boot
 * successfully</strong>, report itself healthy, and then fail deep inside Hikari with
 * {@code "'url' must start with \"jdbc\""} — naming the symptom, not the cause. The
 * operator's first question would be "why is the URL malformed?", when the real answer is
 * "the variable was never set". That is a deploy window spent diagnosing the wrong thing.
 *
 * <p>This class turns that into a message that names the variable:
 *
 * <pre>{@code
 * Cannot start under the prod profile: 2 required environment variables are not set:
 *   EKYC_DB_URL, EKYC_REDIS_HOST
 * }</pre>
 *
 * <p><strong>WHY IT IS A {@link BeanFactoryPostProcessor} AND NOT A {@code @PostConstruct}
 * METHOD.</strong> This is the second version, and the first one was wrong in a way that only
 * running the application revealed. As an ordinary bean with a {@code @PostConstruct} method,
 * the validator was created <em>after</em> the datasources — so Hikari failed first, with
 * {@code "'url' must start with \"jdbc\""}, and the validator's message never appeared. The
 * validator was correct and the operator still got the unhelpful error, because the check ran
 * too late.
 *
 * <p>A {@code BeanFactoryPostProcessor} runs during bean-definition processing, <strong>before
 * any of those beans are instantiated</strong>. The check therefore happens before Hikari is
 * ever asked to build a pool, and the operator gets the message that names the variable.
 *
 * <p><strong>WHY IT RUNS ONLY UNDER {@code prod}.</strong> The sandbox profile deliberately
 * carries development defaults, and the base file carries them too — that is where local work
 * happens. The missing-variable failure is a production concern only, and a validator that
 * fired in the sandbox would stop every developer from running the API.
 *
 * <p><strong>WHY THE MAP GREW — A MEASURED GAP, NOT A HYPOTHESIS.</strong> This map was
 * written when the prod profile declared sixteen bare placeholders. The profile has since
 * grown to twenty-seven, and the map was not updated with it. Measured on 09 Dec 2026 by
 * loading the real prod configuration with only the sixteen mapped variables set: the
 * validator reported <strong>no missing variables at all</strong> — while thirteen bare
 * placeholders, including the three Kafka TLS variables, sat unresolved.
 *
 * <p>Thirteen unguarded variables, of two kinds:
 *
 * <ul>
 *   <li><strong>The Kafka TLS variables.</strong> {@code EKYC_KAFKA_SASL_JAAS_CONFIG},
 *       {@code EKYC_KAFKA_TRUSTSTORE_LOCATION} and {@code EKYC_KAFKA_TRUSTSTORE_PASSWORD}.
 *       These are the three that matter most: they are what make {@code SASL_SSL} mean
 *       anything. Unset, they produce a client that believes it is talking TLS over SASL
 *       and is not — the exact condition the prod profile's own comment says must not
 *       happen, and it happened anyway, because nothing checked.</li>
 *   <li><strong>The ten provider variables.</strong> The provider NAMES. The separate
 *       {@link ProdProfileProviderGuard} refuses a mock provider under prod, so a missing
 *       name does not produce a silent mock — but it produces a confusing failure, or a
 *       binding failure, in a class that has nothing to do with the cause.</li>
 * </ul>
 *
 * <p>The gap was invisible to every existing test, because every existing test set the
 * variables from the MAP. Adding a bare placeholder to the YAML without adding it to the
 * map was a no-op for the suite. {@code ProfileRequiredEnvValidatorTest} now re-derives the
 * bare set from the YAML and asserts the map covers it, so that gap cannot reopen.
 *
 * <p><strong>WHY IT IS NOT A {@code @Component}.</strong> It was one, and that was wrong.
 * A {@code @Component} implementing {@link BeanFactoryPostProcessor} is registered during
 * the component scan — which is itself performed by the
 * {@code ConfigurationClassPostProcessor}, a {@code BeanFactoryPostProcessor} that runs
 * BEFORE every ordinary post-processor. So the validator ran too late to matter.
 *
 * <p>{@link ProfileRequiredEnvEnvironmentPostProcessor} runs it instead, from
 * {@code META-INF/spring.factories} — which is read before the application context is
 * created, so before the scan exists to beat it.
 */
public class ProfileRequiredEnvValidator {

    /**
     * The property paths the prod profile requires from the environment, and the environment
     * variable each one is read from.
     *
     * <p>The mapping is explicit rather than derived. Deriving it would mean scanning every
     * property for a {@code ${...}} pattern and reporting whatever was left over — but that
     * would also catch a placeholder in a value that is not actually required, and would
     * report a property name rather than the variable the operator has to set. The operator
     * sets a VARIABLE. So the message names a variable.
     */
    private static final Map<String, String> REQUIRED = buildRequirements();

    private static Map<String, String> buildRequirements() {
        Map<String, String> requirements = new LinkedHashMap<>();
        requirements.put("spring.datasource.url", "EKYC_DB_URL");
        requirements.put("spring.datasource.username", "EKYC_DB_ADMIN_USER");
        requirements.put("spring.datasource.password", "EKYC_DB_ADMIN_PASSWORD");
        requirements.put("ekyc.datasources.url", "EKYC_DB_URL");
        requirements.put("ekyc.datasources.password", "EKYC_DB_PASSWORD");
        requirements.put("ekyc.datasources.owner-username", "EKYC_DB_OWNER_USER");
        requirements.put("ekyc.datasources.owner-password", "EKYC_DB_OWNER_PASSWORD");
        requirements.put("ekyc.datasources.owner-usernames.shared", "EKYC_DB_OWNER_SHARED");
        requirements.put("ekyc.datasources.owner-passwords.shared", "EKYC_DB_OWNER_SHARED_PASSWORD");
        requirements.put("spring.kafka.bootstrap-servers", "EKYC_KAFKA_BOOTSTRAP");
        requirements.put("spring.kafka.consumer.group-id", "EKYC_KAFKA_GROUP");
        requirements.put("spring.kafka.properties.sasl.jaas.config", "EKYC_KAFKA_SASL_JAAS_CONFIG");
        requirements.put("spring.kafka.properties.ssl.truststore.location", "EKYC_KAFKA_TRUSTSTORE_LOCATION");
        requirements.put("spring.kafka.properties.ssl.truststore.password", "EKYC_KAFKA_TRUSTSTORE_PASSWORD");
        requirements.put("spring.data.redis.host", "EKYC_REDIS_HOST");
        requirements.put("spring.data.redis.password", "EKYC_REDIS_PASSWORD");
        requirements.put("ekyc.providers.ocr.name", "EKYC_OCR_PROVIDER");
        requirements.put("ekyc.providers.ocr.model-version", "EKYC_OCR_MODEL_VERSION");
        requirements.put("ekyc.providers.liveness.name", "EKYC_LIVENESS_PROVIDER");
        requirements.put("ekyc.providers.liveness.model-version", "EKYC_LIVENESS_MODEL_VERSION");
        requirements.put("ekyc.providers.face-match.name", "EKYC_FACE_PROVIDER");
        requirements.put("ekyc.providers.face-match.model-version", "EKYC_FACE_MODEL_VERSION");
        requirements.put("ekyc.providers.screening.name", "EKYC_SCREENING_PROVIDER");
        requirements.put("ekyc.providers.screening.model-version", "EKYC_SCREENING_MODEL_VERSION");
        requirements.put("ekyc.providers.email.name", "EKYC_EMAIL_PROVIDER");
        requirements.put("ekyc.providers.sms.name", "EKYC_SMS_PROVIDER");
        requirements.put("ekyc.cors.allowed-origins", "EKYC_CORS_ALLOWED_ORIGINS");
        requirements.put("ekyc.encryption.master-key", "EKYC_ENCRYPTION_MASTER_KEY");
        requirements.put("ekyc.jwt.secret", "EKYC_JWT_SECRET");
        requirements.put("ekyc.session.web-base-url", "EKYC_WEB_BASE_URL");
        return Collections.unmodifiableMap(requirements);
    }

    /**
     * <strong>WHY THIS CLASS IS NOT A BEAN AT ALL.</strong> It was a
     * {@code @Component} implementing {@link BeanFactoryPostProcessor}, and that was wrong
     * twice over.
     *
     * <p>First: a component-scanned post-processor is registered during the component scan,
     * which is itself performed by the {@code ConfigurationClassPostProcessor} — a
     * {@code BeanFactoryPostProcessor} that runs BEFORE every ordinary post-processor. So
     * an ordinary post-processor cannot beat the scan.
     *
     * <p>Second, and worse: the API's {@code KafkaHealthIndicator} carries
     * {@code @ConditionalOnProperty(prefix = "spring.kafka", name = "bootstrap-servers")},
     * and that condition is evaluated during the scan. Under the prod profile the property
     * is the bare placeholder {@code ${EKYC_KAFKA_BOOTSTRAP}}, and the condition's
     * resolution throws.
     *
     * <p>Measured by running the packaged jar under the prod profile with nothing set, the
     * actual failure was:
     *
     * <pre>{@code
     * Caused by: org.springframework.util.PlaceholderResolutionException:
     *   Could not resolve placeholder 'EKYC_KAFKA_BOOTSTRAP' in value "${EKYC_KAFKA_BOOTSTRAP}"
     * }</pre>
     *
     * <p>That is the EXACT failure this class exists to replace, and it was winning.
     *
     * <p><strong>WHERE THE CHECK RUNS NOW.</strong>
     * {@link ProfileRequiredEnvEnvironmentPostProcessor} — an
     * {@link org.springframework.boot.env.EnvironmentPostProcessor}, registered through
     * {@code META-INF/spring.factories}. It runs during the
     * {@code ApplicationEnvironmentPreparedEvent}, which fires BEFORE the application
     * context is created at all — so before the scan, before any condition is evaluated,
     * and before any bean is created.
     *
     * <p>Measured: at that point the prod profile's YAML is already loaded (the raw value
     * of {@code spring.kafka.bootstrap-servers} reads
     * {@code ${EKYC_KAFKA_BOOTSTRAP}}) and the active profile is already {@code prod}. So
     * the check sees everything it needs.
     *
     * <p><strong>WHY {@code spring.factories} AND NOT THE COMPONENT SCAN.</strong> The
     * {@code spring.factories} file is read before anything else in the boot sequence. A
     * validator registered there cannot be defeated by the scan, because the scan has not
     * happened yet.
     */
    public ProfileRequiredEnvValidator() {
    }

    /**
     * The check itself, over an environment.
     *
     * <p><strong>WHY IT IS STATIC.</strong> The check is called from
     * {@link ProfileRequiredEnvEnvironmentPostProcessor}, which is instantiated by the
     * framework before the context exists and therefore cannot have anything autowired into
     * it. A static method takes the environment as an argument and needs nothing else.
     *
     * @param environment the environment to check
     * @throws IllegalStateException naming every missing variable
     */
    public static void check(Environment environment) {
        if (environment == null) {
            throw new IllegalStateException(
                    "Cannot validate the required environment variables: no Environment is "
                            + "available, so the check would silently pass.");
        }

        List<String> missing = new ArrayList<>();

        for (Map.Entry<String, String> requirement : REQUIRED.entrySet()) {
            String propertyPath = requirement.getKey();
            String variableName = requirement.getValue();

            String value = readRaw(environment, propertyPath);

            if (value == null || isUnresolvedPlaceholder(value)) {
                // Prefer the name INSIDE the placeholder — it is the variable that was not
                // resolved, read from the value itself rather than from a table that could
                // drift away from the YAML. Fall back to the declared mapping when the
                // property is absent entirely (no value at all to read a name from).
                String unresolvedName = extractVariableName(value);
                String name = unresolvedName != null ? unresolvedName : variableName;

                // De-duplicate: several property paths can be read from the same variable
                // (spring.datasource.url and ekyc.datasources.url are both EKYC_DB_URL), and
                // the operator sets a variable, not a property. Listing it twice would read
                // like two different problems.
                if (!missing.contains(name)) {
                    missing.add(name);
                }
            }
        }

        if (!missing.isEmpty()) {
            throw new IllegalStateException(buildMessage(missing));
        }
    }

    /**
     * Reads a property, distinguishing "resolved to a value" from "is an unresolved
     * placeholder".
     *
     * <p><strong>WHY THE TRY/CATCH.</strong> {@code environment.getProperty(key)} resolves
     * placeholders against the whole property source stack, and THROWS
     * {@code PlaceholderResolutionException} when one cannot be resolved. That throw is the
     * signal this class is looking for — so it is caught, not propagated. Letting it escape
     * would mean the validator threw a Spring exception naming the FIRST missing PROPERTY,
     * before it could collect the full list and before it could say anything about the
     * VARIABLE the operator has to set.
     *
     * <p><strong>WHY NOT THE FIRST NON-NULL RAW VALUE.</strong> That was the first version,
     * and it was wrong — and the test caught it. The YAML source holds the literal text
     * {@code "${EKYC_DB_URL}"}, while the value that actually resolves comes from a
     * HIGHER-priority source (the environment, or a system property). Reading the first
     * non-null raw value therefore found the YAML's placeholder even when the variable was
     * perfectly set, and reported all fourteen variables as missing on a fully-configured prod
     * profile. {@code getProperty} resolves against the whole stack, so it sees the value that
     * actually wins.
     *
     * @return the resolved value, or the raw placeholder text when it cannot be resolved
     */
    private static String readRaw(Environment environment, String propertyPath) {
        try {
            return environment.getProperty(propertyPath);
        } catch (org.springframework.util.PlaceholderResolutionException e) {
            // The value IS an unresolved placeholder. Return the raw text so the variable
            // name can be read out of it.
            return rawValueOf(environment, propertyPath);
        }
    }

    /**
     * Returns the raw, unresolved text of a property — the placeholder as written in the
     * configuration file.
     */
    private static String rawValueOf(Environment environment, String propertyPath) {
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
     * Returns true when the value is a placeholder Spring could not resolve.
     *
     * <p>The shape is exact — {@code ${NAME}} — so that a legitimate value that merely
     * contains a dollar sign or a brace is not mistaken for one.
     */
    private static boolean isUnresolvedPlaceholder(String value) {
        return value.startsWith("${") && value.endsWith("}");
    }

    /**
     * Reads the variable name out of an unresolved placeholder.
     *
     * <p>{@code "${EKYC_DB_URL}"} yields {@code "EKYC_DB_URL"}. Returns {@code null} when the
     * value is not a placeholder.
     */
    private static String extractVariableName(String value) {
        if (!isUnresolvedPlaceholder(value)) {
            return null;
        }
        String name = value.substring(2, value.length() - 1);
        return name.isBlank() ? null : name;
    }

    private static String buildMessage(List<String> missing) {
        StringBuilder message = new StringBuilder()
                .append("Cannot start under the prod profile: ")
                .append(missing.size())
                .append(missing.size() == 1 ? " required environment variable is" : " required environment variables are")
                .append(" not set:");

        for (String variable : missing) {
            message.append(System.lineSeparator()).append("  ").append(variable);
        }

        return message.append(System.lineSeparator())
                .append("Set them in the environment before starting the API. ")
                .append("A default is deliberately absent from application-prod.yml: ")
                .append("a default there is either a secret in the repository or a production ")
                .append("service silently talking to localhost.")
                .toString();
    }
}
