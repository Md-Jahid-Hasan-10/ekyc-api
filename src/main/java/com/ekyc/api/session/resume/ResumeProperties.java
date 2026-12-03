package com.ekyc.api.session.resume;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The resume flow's configuration.
 *
 * <p><strong>THE TWO TTLs ARE SEPARATE, AND THEY MEASURE DIFFERENT THINGS.</strong>
 *
 * <ul>
 *   <li>The {@code linkTtl} is <strong>twenty-four hours</strong> — the window in which a
 *       resume link works. It is long because the journey may span days, and it is bounded
 *       because a link is a bearer credential that a household member might open.</li>
 *   <li>The {@code otpTtl} is <strong>twenty-four hours</strong> too, and for the same
 *       reason: the fallback exists for a customer who comes back the next day.</li>
 * </ul>
 *
 * <p><strong>WHY THE OTP TTL IS SO MUCH LONGER THAN THE STEP OTP'S FIVE MINUTES.</strong> The
 * PHONE_OTP step's code is short-lived because the customer is right there, on the page,
 * waiting for it. The resume code is sent to a customer who is NOT on the page — they are
 * somewhere else, and the message may not arrive for minutes. A five-minute code would be
 * expired before a customer on mobile data had finished reading it. The two codes protect
 * against different abuse and have different lifetimes, and they live in different tables
 * for exactly that reason.
 *
 * <p><strong>WHY THE BUDGETS ARE CONFIGURATION AND NOT CONSTANTS.</strong> Same reasoning
 * as {@link com.ekyc.api.session.otp.OtpProperties}: these are tenant-facing operational
 * facts of a fraud control, and a bank that has been through a fraud incident needs to be
 * able to tighten them without a rebuild.
 */
@ConfigurationProperties(prefix = "ekyc.resume")
public class ResumeProperties {

    /**
     * How long a resume link stays valid.
     *
     * <p>Twenty-four hours. The journey must survive a night; it must not survive a week.
     */
    private Duration linkTtl = Duration.ofHours(24);

    /**
     * How long a resume OTP stays valid.
     *
     * <p>Twenty-four hours, for the same reason the link's is.
     */
    private Duration otpTtl = Duration.ofHours(24);

    /**
     * How many times a resume OTP may be submitted before that phone+session is locked.
     *
     * <p>Five. Six digits is a million possibilities, so five guesses is a five-in-a-
     * million chance — negligible — while a hundred and fifty guesses would not be.
     */
    private int maxAttempts = 5;

    /**
     * How many times a resume OTP may be RESENT within the resend window.
     *
     * <p>Three, per hour. This is the SEND budget: it stops a script turning the endpoint
     * into a way to spam a phone number.
     */
    private int maxResends = 3;

    /**
     * The window the resend budget is counted over.
     *
     * <p>One hour.
     */
    private Duration resendWindow = Duration.ofHours(1);

    /**
     * The number of digits in a resume OTP.
     *
     * <p>Six, for the same reason the step's code is six.
     */
    private int codeDigits = 6;

    public Duration getLinkTtl() {
        return linkTtl;
    }

    public void setLinkTtl(Duration linkTtl) {
        this.linkTtl = linkTtl;
    }

    public Duration getOtpTtl() {
        return otpTtl;
    }

    public void setOtpTtl(Duration otpTtl) {
        this.otpTtl = otpTtl;
    }

    public int getMaxAttempts() {
        return maxAttempts;
    }

    public void setMaxAttempts(int maxAttempts) {
        this.maxAttempts = maxAttempts;
    }

    public int getMaxResends() {
        return maxResends;
    }

    public void setMaxResends(int maxResends) {
        this.maxResends = maxResends;
    }

    public int getCodeDigits() {
        return codeDigits;
    }

    public void setCodeDigits(int codeDigits) {
        this.codeDigits = codeDigits;
    }

    public Duration getResendWindow() {
        return resendWindow;
    }

    public void setResendWindow(Duration resendWindow) {
        this.resendWindow = resendWindow;
    }
}
