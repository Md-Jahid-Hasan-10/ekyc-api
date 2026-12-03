package com.ekyc.api.session.otp;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Component;

/**
 * The mock sender: it logs the code instead of delivering it.
 *
 * <p><strong>WHY THIS EXISTS INSTEAD OF WAITING FOR THE REAL PROVIDER.</strong> The SMS
 * provider contract is business-owned and may be late. A customer journey that cannot send
 * a code cannot be built, cannot be tested end to end, and cannot be demonstrated to a bank
 * — and all three of those are needed before the provider arrives. The mock lets the whole
 * journey be built and proved now, and the real provider replaces this class through the
 * {@link OtpSender} port without touching a line of the step's logic.
 *
 * <p><strong>WHY THE CODE IS NOT LOGGED.</strong> The mock logs that a code was sent, to
 * where, on which channel — and it logs the code's HASH, so an operator debugging a
 * failed journey can confirm which code went out without the log becoming a list of live
 * credentials. A development log is a development log; a production log is read by people
 * who are not the developers.
 *
 * <p><strong>WHY IT IS A COMPONENT AND NOT A BEAN OF A CONFIGURABLE TYPE.</strong> When
 * the real provider lands it will be a second {@link OtpSender} and the choice between
 * them becomes a configuration question with a profile-specific default. Wiring two
 * implementations of one interface behind a property now, with only one of them present,
 * would be an abstraction with a single inhabitant — and abstractions with a single
 * inhabitant are usually a guess about a second one that never arrives.
 */
@Component
public class MockOtpSender implements OtpSender {

    private static final Logger log = LoggerFactory.getLogger(MockOtpSender.class);

    /**
     * The mock never fails.
     *
     * <p>A mock that failed would make every journey untestable. A real provider's
     * failures are simulated by the tests that need them, explicitly, rather than by the
     * sender being unreliable.
     */
    @Override
    public void send(OtpChannel channel, String recipient, String code, String purpose) {
        // THE CODE IS NOT LOGGED. The hash is — see the class javadoc.
        log.info("MOCK {} send for {} — code hash {}. The code was NOT delivered to anyone.",
                channel, mask(recipient), com.ekyc.api.session.FieldEncryptionService.hash(code));
    }

    /**
     * Masks the recipient before it reaches the log.
     *
     * <p>The same masking the platform uses everywhere else: last four digits for a phone,
     * first character for an email. A log line that carries a full contact detail is a
     * copy of it, and copies leak.
     */
    private String mask(String recipient) {
        if (recipient == null || recipient.isBlank()) {
            return "(none)";
        }
        if (recipient.contains("@")) {
            return com.ekyc.api.session.FieldEncryptionService.maskEmail(recipient);
        }
        String digits = recipient.replaceAll("\\D", "");
        if (digits.length() <= 4) {
            return digits;
        }
        return "***" + digits.substring(digits.length() - 4);
    }
}
