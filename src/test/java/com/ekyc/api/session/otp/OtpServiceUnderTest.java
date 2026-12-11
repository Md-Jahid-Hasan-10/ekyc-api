package com.ekyc.api.session.otp;

import com.ekyc.api.session.EncryptionProperties;
import com.ekyc.api.session.FieldEncryptionService;
import com.ekyc.api.session.SessionTenantScope;
import com.ekyc.api.session.step.SessionStepRepository;
import java.util.UUID;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * The OTP service, wired by hand for the integration tests.
 *
 * <p><strong>WHY THIS EXISTS RATHER THAN A SPRING CONTEXT.</strong> The integration tests
 * build their own {@code JdbcTemplate}s over Testcontainers' DataSource instead of
 * starting a context, because the module's WIRING is part of what is under test — a
 * context would hide it. So the graph is assembled here, the same way
 * {@code SessionTestFixture} assembles the session module's.
 *
 * <p><strong>AND WHY THE PHONE CHANNEL IS THE DEFAULT.</strong> Every journey in this
 * platform that has an OTP step has a PHONE one, and the fixed-code work is about the
 * phone channel specifically. Making the channel a parameter of every call would put the
 * channel in every test's noise; making it the default here means a test that is about
 * the FIXED CODE reads as a test about the fixed code.
 *
 * <p><strong>THE OUTBOX WRITER IS ABSENT, AND THAT IS DELIBERATE.</strong>
 * {@link OtpService} has a seven-argument constructor that does not publish events, and
 * Spring uses the eight-argument one that does. Using the seven-argument one here keeps
 * the test about the OTP and not about the event path — the event path has its own tests,
 * and a test that asserted on events here would be asserting on a second subject.
 */
public final class OtpServiceUnderTest {

    private final OtpService service;

    private final OtpSender sender;

    /**
     * Builds the service over the session schema's template.
     *
     * @param sessionTemplate the session schema's template
     * @param tenantScope     the session tenant scope
     * @param sender          the sender
     * @param properties      the OTP configuration — this is where fixed mode is switched
     *                        on
     */
    public OtpServiceUnderTest(
            JdbcTemplate sessionTemplate,
            SessionTenantScope tenantScope,
            OtpSender sender,
            OtpProperties properties) {

        this.sender = sender;

        EncryptionProperties encryptionProperties = new EncryptionProperties();
        encryptionProperties.setMasterKey(java.util.Base64.getEncoder().encodeToString(
                "0123456789abcdef0123456789abcdef"
                        .getBytes(java.nio.charset.StandardCharsets.UTF_8)));

        this.service = new OtpService(
                new OtpRepository(sessionTemplate),
                sender,
                new OtpCodeGenerator(),
                properties,
                new FieldEncryptionService(encryptionProperties),
                tenantScope,
                new SessionStepRepository(sessionTemplate));
    }

    /**
     * Issues a code for a phone number.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param phone     the number, as the customer typed it
     */
    public void issue(UUID clientId, UUID sessionId, String phone) {
        service.issueForPhone(clientId, sessionId, phone);
    }

    /**
     * Verifies a submitted code on the phone channel.
     *
     * @param clientId  the tenant
     * @param sessionId the session
     * @param code      the code, as the customer typed it
     */
    public void verify(UUID clientId, UUID sessionId, String code) {
        service.verify(clientId, sessionId, OtpChannel.PHONE, code);
    }

    /**
     * The sender the service was built with.
     *
     * @return the sender
     */
    public OtpSender sender() {
        return sender;
    }
}
