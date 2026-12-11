package com.ekyc.api.session.otp;

import java.time.Duration;
import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The OTP step's configuration.
 *
 * <p><strong>WHY THE TTL AND THE BUDGETS ARE CONFIGURATION AND NOT CONSTANTS.</strong> The
 * PRD fixes them at five minutes, five attempts and three resends per hour, and those are
 * the defaults here — but they are the tenant-facing operational facts of a fraud control,
 * and a bank that has been through a fraud incident needs to be able to tighten them
 * without a rebuild. The values live in one place so that changing them is a configuration
 * change rather than a code change.
 *
 * <p><strong>WHY THE RESEND BUDGET IS SEPARATE FROM THE ATTEMPT BUDGET.</strong> They
 * limit different abuse. The attempt budget stops somebody guessing a code — six-digit
 * codes are guessable, and an unbounded number of guesses makes them so. The resend budget
 * stops somebody *causing* sends: a script that calls the send endpoint ten thousand
 * times turns the platform into a way to spam a phone number at the carrier's expense. A
 * customer who has not received their code needs a resend; a customer who has received
 * five codes and typed them all wrong needs a lock.
 *
 * <p><strong>WHY THERE IS NO "WHICH PROVIDER" PROPERTY HERE.</strong> The provider is
 * already chosen by {@code ekyc.providers.sms.name} and {@code ekyc.providers.email.name},
 * and the prod profile's {@code ProdProfileProviderGuard} already refuses to start if
 * either of them names a mock. A second property saying which sender to use would be a
 * second answer to a question that already has one — and the two could disagree, with the
 * guard checking one and the step using the other. There is exactly one setting for the
 * provider, and it is the one the guard reads.
 */
@ConfigurationProperties(prefix = "ekyc.otp")
public class OtpProperties {

    /**
     * How long a code stays valid.
     *
     * <p>Five minutes. Long enough for a customer to find the message, switch to the
     * browser, type the code — and short enough that a code sitting in an SMS inbox is
     * not worth stealing by the time somebody thinks to.
     */
    private Duration ttl = Duration.ofMinutes(5);

    /**
     * How many times a code may be submitted before the channel is locked.
     *
     * <p>Five. Six digits is a million possibilities, so five guesses is a five-in-a-
     * million chance — negligible — while a hundred and fifty guesses would not be.
     */
    private int maxAttempts = 5;

    /**
     * How many times a code may be RESENT within the resend window.
     *
     * <p>Three, per hour.
     */
    private int maxResends = 3;

    /**
     * The window the resend budget is counted over.
     *
     * <p>One hour.
     */
    private Duration resendWindow = Duration.ofHours(1);

    /**
     * The number of digits in a code.
     *
     * <p>Six. It is the number every OTP in the world uses, and a customer who has been
     * told "your code is 6 digits" by another service should not have to read a sentence
     * to find out ours is different.
     */
    private int codeDigits = 6;

    /**
     * Whether every code is the FIXED one.
     *
     * <p><strong>OFF BY DEFAULT, AND THE DEFAULT IS THE ONLY SAFE ONE.</strong> A fixed code
     * is a credential that is published in the repository. A build that turns it on
     * accidentally hands every customer of that build the same code, and the code proves
     * nothing about a phone number.
     *
     * <p>It is OFF here, in the profile-agnostic file, and it is turned ON in the SANDBOX
     * profile only — the profile that points at mock providers and a local database. The
     * prod profile states it as false EXPLICITLY, so the dangerous value cannot be
     * reached by accident: only by an edit that also has to edit the prod file.
     */
    private boolean fixedEnabled = false;

    /**
     * The code every code is, when {@link #fixedEnabled} is on.
     *
     * <p>Six digits, so it fits the shape the customer is told to expect. It is a
     * configuration value and not a constant, because the sandbox that uses it may want
     * a different one — and because a value that has to be changed in one place is
     * changed in one place.
     */
    private String fixedValue = "111111";

    public Duration getTtl() {
        return ttl;
    }

    public void setTtl(Duration ttl) {
        this.ttl = ttl;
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

    public Duration getResendWindow() {
        return resendWindow;
    }

    public void setResendWindow(Duration resendWindow) {
        this.resendWindow = resendWindow;
    }

    public int getCodeDigits() {
        return codeDigits;
    }

    public void setCodeDigits(int codeDigits) {
        this.codeDigits = codeDigits;
    }

    public boolean isFixedEnabled() {
        return fixedEnabled;
    }

    public void setFixedEnabled(boolean fixedEnabled) {
        this.fixedEnabled = fixedEnabled;
    }

    public String getFixedValue() {
        return fixedValue;
    }

    public void setFixedValue(String fixedValue) {
        this.fixedValue = fixedValue;
    }
}
