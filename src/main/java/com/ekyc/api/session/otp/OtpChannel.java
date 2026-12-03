package com.ekyc.api.session.otp;

/**
 * Which channel an OTP was delivered on.
 *
 * <p><strong>WHY THIS IS AN ENUM AND NOT A STRING.</strong> The two channels have different
 * rate limits, different retry budgets and different consequences — five wrong phone codes
 * locks the phone, five wrong email codes locks the email. The channel therefore has to be
 * recorded on every attempt (it is the {@code purpose} column of
 * {@code session.otp_attempts}), and it has to be a value the database can constrain.
 *
 * <p><strong>AND WHY IT IS NOT THE STEP TYPE.</strong> A step may have several purposes over
 * its life, and the retry budget belongs to the purpose, not to the step. {@code PHONE_OTP}
 * and {@code EMAIL_OTP} happen to be one channel each today; the two concepts are still
 * different, and the table that stores the count is deliberately narrower than the table
 * that stores the step.
 *
 * <p><strong>WHY THE CONSTANT IS NAMED {@code PHONE} AND NOT {@code SMS}.</strong> The
 * constant's NAME is the value the database stores and the value the API reports, and
 * there is exactly one vocabulary for it: {@code PHONE} and {@code EMAIL}. Those are the
 * words the {@code otp_attempts.purpose} CHECK constraint allows, the words the
 * {@code otp_challenges.channel} CHECK constraint allows, and the words the rest of the
 * platform already uses for the {@code PHONE_OTP} step.
 *
 * <p><strong>THIS WAS A MEASURED BUG, NOT A MATTER OF TASTE.</strong> This enum used to be
 * {@code SMS("PHONE")} — a constant named differently from the value it persisted — and the
 * repository read the column back with {@code OtpChannel.valueOf(...)}. That worked for
 * writing and threw {@code No enum constant OtpChannel.PHONE} for reading. The defect was
 * found by RUNNING the integration test, and it would have broken every challenge read in
 * production.
 *
 * <p>The lesson is the reason there is no second field here: a mapping between a name and
 * a stored value is a second vocabulary, and the second vocabulary is where the bug lived.
 * With the name and the stored value being the same word, {@code name()} is the value and
 * {@code valueOf(name())} is the round trip.
 */
public enum OtpChannel {

    /**
     * Delivered by SMS to a phone number.
     *
     * <p><strong>THE NAME IS {@code PHONE}, AND THE TRANSPORT IS SMS.</strong> The
     * channel names the CONTACT, not the wire. What carries the code is the sender's
     * business — the platform decides that when the code is sent, and a different tenant
     * could carry the same channel over a different transport.
     */
    PHONE,

    /**
     * Delivered by email to an email address.
     */
    EMAIL;

    /**
     * The purpose this channel is recorded as.
     *
     * <p><strong>THIS IS THE CONSTANT'S OWN NAME, AND THAT IS THE POINT.</strong> The
     * column is {@code purpose text NOT NULL CHECK (purpose IN ('PHONE', 'EMAIL'))}, and
     * the constant's name is one of those two strings — so there is no mapping to keep
     * honest.
     *
     * @return {@code PHONE} or {@code EMAIL}
     */
    public String purpose() {
        return name();
    }
}
