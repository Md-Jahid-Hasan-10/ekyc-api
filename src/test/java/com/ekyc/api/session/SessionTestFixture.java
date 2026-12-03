package com.ekyc.api.session;

import com.ekyc.api.client.ClientTenantScope;
import com.ekyc.api.gateway.GatewayProperties;
import com.ekyc.api.session.otp.OtpChannel;
import com.ekyc.api.session.otp.OtpCodeGenerator;
import com.ekyc.api.session.otp.OtpSender;
import com.ekyc.api.session.resume.ResumeProperties;
import com.ekyc.api.session.resume.ResumeRepository;
import com.ekyc.api.session.resume.ResumeService;
import com.ekyc.api.session.uniqueness.SessionUniquenessService;
import com.ekyc.api.session.uniqueness.UniquenessProperties;
import com.ekyc.api.session.uniqueness.UniquenessRepository;
import com.ekyc.contracts.envelope.Environment;
import java.time.Duration;
import java.util.Base64;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * Wires the session module's dependency graph for the integration tests.
 *
 * <p><strong>WHY THIS EXISTS, AND WHY IT IS ONE FILE.</strong> The session module's
 * services are constructed by hand in the integration tests, because the tests build
 * their own {@code JdbcTemplate}s over Testcontainers' DataSource rather than starting a
 * Spring context — the module's wiring is exactly what is under test, so a context would
 * hide it. But the graph grew in task 8.6: {@link SessionService} now needs a
 * {@link SessionUniquenessService} and an {@link UniquenessRepository}, and the
 * uniqueness service needs a {@link ResumeService}, which needs a
 * {@link ResumeRepository}, an {@link OtpSender}, an {@link OtpCodeGenerator} and a
 * {@link ResumeProperties}.
 *
 * <p>Five integration test files each hand-rolling that graph means five places to
 * forget a dependency, and a forgotten dependency is a constructor error at compile time
 * in a file that has nothing to do with the change. So the graph is built once here.
 *
 * <p><strong>THE SENDER IS A NO-OP, AND THAT IS CORRECT FOR THESE TESTS.</strong> The
 * uniqueness rule issues a resume LINK, not a code — the platform hands the link to the
 * bank — so no message is sent when the refusal path runs. The sender exists only because
 * {@link ResumeService} requires one, and a no-op sender keeps the test honest: if a test
 * ever asserts that a code was sent, it will find none.
 */
public final class SessionTestFixture {

    private SessionTestFixture() {
    }

    /**
     * Builds a session service with the whole graph wired.
     *
     * @param sessionDataSource the session schema's app DataSource
     * @param clientDataSource  the client schema's app DataSource
     * @return the service under test, plus the pieces a test may need to inspect
     */
    public static Wiring build(DataSource sessionDataSource, DataSource clientDataSource) {
        return build(sessionDataSource, clientDataSource, Duration.ofHours(24));
    }

    /**
     * Builds a session service with the whole graph wired, and an explicit retry window.
     *
     * @param sessionDataSource  the session schema's app DataSource
     * @param clientDataSource   the client schema's app DataSource
     * @param abandonedRetryWindow how long an ABANDONED session still blocks
     * @return the wiring
     */
    public static Wiring build(DataSource sessionDataSource, DataSource clientDataSource,
            Duration abandonedRetryWindow) {

        GatewayProperties gatewayProperties = new GatewayProperties();
        gatewayProperties.setEnvironment(Environment.SANDBOX);

        // ONE JdbcTemplate per pool, and the scope's transaction manager is built from
        // the SESSION pool's own DataSource — so the transaction and the queries share one
        // connection BY CONSTRUCTION (decision D73).
        JdbcTemplate sessionTemplate = new JdbcTemplate(sessionDataSource);
        JdbcTemplate clientTemplate = new JdbcTemplate(clientDataSource);

        SessionTenantScope tenantScope =
                new SessionTenantScope(sessionTemplate, gatewayProperties);

        // The CLIENT pool's own scope, for the configuration-version lookup.
        //
        // The tenant setting has to be on the connection the CLIENT pool hands out, and
        // the session scope applies it to the SESSION pool. Using the session scope for a
        // client-pool query leaves that connection with no tenant, and the RLS policy
        // hides the row — so the lookup returns empty and every session creation fails
        // with "no published configuration version".
        ClientTenantScope clientTenantScope =
                new ClientTenantScope(clientTemplate, gatewayProperties);

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));
        FieldEncryptionService encryption = new FieldEncryptionService(encryptionProperties);

        SessionProperties sessionProperties = new SessionProperties();
        sessionProperties.setWebBaseUrl("http://localhost:3000");

        ResumeProperties resumeProperties = new ResumeProperties();
        resumeProperties.setLinkTtl(Duration.ofHours(24));
        resumeProperties.setOtpTtl(Duration.ofHours(24));
        resumeProperties.setMaxAttempts(5);
        resumeProperties.setMaxResends(3);
        resumeProperties.setResendWindow(Duration.ofHours(1));

        ResumeService resumeService = new ResumeService(
                new ResumeRepository(sessionTemplate),
                new NoopSender(),
                new OtpCodeGenerator(),
                resumeProperties,
                tenantScope,
                sessionProperties);

        UniquenessProperties uniquenessProperties = new UniquenessProperties();
        uniquenessProperties.setAbandonedRetryWindow(abandonedRetryWindow);

        UniquenessRepository uniquenessRepository =
                new UniquenessRepository(sessionTemplate);

        SessionUniquenessService uniquenessService = new SessionUniquenessService(
                uniquenessRepository, resumeService, uniquenessProperties);

        SessionService sessionService = new SessionService(
                sessionTemplate, clientTemplate, tenantScope, clientTenantScope,
                sessionProperties, encryption, uniquenessService, uniquenessRepository);

        return new Wiring(sessionService, resumeService, uniquenessService,
                uniquenessRepository, tenantScope, sessionTemplate, clientTemplate,
                sessionProperties, encryption);
    }

    /**
     * A sender that sends nothing.
     *
     * <p><strong>AND IT RECORDS THE ATTEMPT, SO A TEST CAN PROVE NOTHING WAS SENT.</strong>
     * The uniqueness rule's refusal path issues a LINK, not a code, and the task requires
     * the refusal to happen BEFORE any OTP is sent. A test that wants to prove that has to
     * be able to see "no code was sent" — and a sender that discards its argument proves
     * it only by being unable to fail the test.
     */
    public static final class NoopSender implements OtpSender {

        private final java.util.List<String> sent = new java.util.ArrayList<>();

        @Override
        public void send(OtpChannel channel, String recipient, String code, String purpose) {
            sent.add(recipient);
        }

        int sentCount() {
            return sent.size();
        }
    }

    /**
     * Everything the tests need from the wiring.
     *
     * @param sessionService      the service under test
     * @param resumeService       the resume service, for the refusal link's redemption
     * @param uniquenessService   the uniqueness rule
     * @param uniquenessRepository the repository behind it
     * @param tenantScope         the session tenant scope
     * @param sessionTemplate     the session schema's template
     * @param clientTemplate      the client schema's template
     * @param sessionProperties   the session properties
     * @param encryption          the field encryption service
     */
    public record Wiring(
            SessionService sessionService,
            ResumeService resumeService,
            SessionUniquenessService uniquenessService,
            UniquenessRepository uniquenessRepository,
            SessionTenantScope tenantScope,
            JdbcTemplate sessionTemplate,
            JdbcTemplate clientTemplate,
            SessionProperties sessionProperties,
            FieldEncryptionService encryption) {
    }
}
