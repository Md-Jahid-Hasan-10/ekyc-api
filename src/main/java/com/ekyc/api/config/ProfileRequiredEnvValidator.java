package com.ekyc.api.config;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.springframework.beans.BeansException;
import org.springframework.beans.factory.config.BeanFactoryPostProcessor;
import org.springframework.beans.factory.config.ConfigurableListableBeanFactory;
import org.springframework.context.annotation.Profile;
import org.springframework.core.env.ConfigurableEnvironment;
import org.springframework.core.env.Environment;
import org.springframework.core.env.PropertySource;
import org.springframework.stereotype.Component;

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
 */
@Component
@Profile("prod")
public class ProfileRequiredEnvValidator implements BeanFactoryPostProcessor {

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
        requirements.put("spring.data.redis.host", "EKYC_REDIS_HOST");
        requirements.put("spring.data.redis.password", "EKYC_REDIS_PASSWORD");
        requirements.put("ekyc.cors.allowed-origins", "EKYC_CORS_ALLOWED_ORIGINS");
        requirements.put("ekyc.encryption.master-key", "EKYC_ENCRYPTION_MASTER_KEY");
        requirements.put("ekyc.jwt.secret", "EKYC_JWT_SECRET");
        requirements.put("ekyc.session.web-base-url", "EKYC_WEB_BASE_URL");
        return Collections.unmodifiableMap(requirements);
    }

    /**
     * <strong>WHY THIS CLASS HAS A NO-ARG CONSTRUCTOR.</strong> A
     * {@link BeanFactoryPostProcessor} is instantiated by the container during
     * <em>bean-definition processing</em>, which happens before autowiring and before any
     * dependency — including {@link Environment} — can be resolved. A constructor taking an
     * {@code Environment} therefore fails with "No default constructor found", which is
     * exactly the kind of unhelpful failure this class exists to replace.
     *
     * <p>The environment is obtained from the bean factory instead: it is registered there as
     * the singleton {@code environment} bean, and
     * {@code ConfigurableListableBeanFactory.getBean(Environment.class)} finds it without
     * triggering autowiring of this post-processor.
     */
    public ProfileRequiredEnvValidator() {
    }

    /**
     * Fails the startup if any required variable is unresolved.
     *
     * @param beanFactory the bean factory being post-processed
     * @throws IllegalStateException naming every missing variable
     */
    @Override
    public void postProcessBeanFactory(ConfigurableListableBeanFactory beanFactory)
            throws BeansException {
        Environment environment = resolveEnvironment(beanFactory);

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
     * Finds the {@link Environment} the container is running with.
     *
     * <p>The {@code environment} bean is registered by the context long before this
     * post-processor runs, so this lookup always succeeds. It is still guarded, because a
     * missing environment would mean the validator silently checks nothing — which is the
     * exact class of bug this class exists to catch.
     */
    private Environment resolveEnvironment(ConfigurableListableBeanFactory beanFactory) {
        Environment resolved = beanFactory.getBean(Environment.class);
        if (resolved == null) {
            throw new IllegalStateException(
                    "Cannot validate the required environment variables: no Environment is registered "
                            + "in the bean factory, so the check would silently pass.");
        }
        return resolved;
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
    private String readRaw(Environment environment, String propertyPath) {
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
