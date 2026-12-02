package com.ekyc.api.session.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Pattern;
import jakarta.validation.constraints.Size;

/**
 * The session module's request bodies, in one file.
 *
 * <p><strong>THE TWO REQUESTS BELOW HAVE DIFFERENT CALLERS, AND THAT IS WHY THEY ARE
 * SEPARATE TYPES.</strong>
 *
 * <ul>
 *   <li>{@link CreateSession} is called by the BANK, authenticated with an API key. The
 *       bank already knows who the customer is — it holds their NID, their phone number,
 *       their customer reference. It is telling the platform "start a journey for this
 *       person".</li>
 *   <li>{@link ExchangeHandoffCode} is called by the CUSTOMER, unauthenticated, from the
 *       hosted flow page. They have nothing but the code the bank handed them.</li>
 * </ul>
 *
 * <p>They are different types rather than one request with optional fields, because a
 * single type would let a customer-facing endpoint accept a {@code customerReference} and a
 * bank-facing endpoint accept a {@code handoffCode}, and each would silently ignore the
 * field it does not understand.
 */
public final class SessionRequests {

    private SessionRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The session-creation request.
     *
     * <p><strong>{@code customerReference} IS THE BANK'S OWN IDENTIFIER FOR THE CUSTOMER,
     * NOT A NAME.</strong> It is whatever the bank's system calls this customer: an account
     * number, a customer id, a file reference. The platform stores it and uses it to enforce
     * "one active session per (tenant, customerReference)" — task 8.6 — so it must be
     * stable and must be unique within the tenant. It is NOT the customer's name and NOT
     * their NID.
     *
     * <p><strong>{@code customerEmail} IS OPTIONAL, AND OPTIONAL FOR A REASON.</strong> The
     * bank may already know the customer's email and pass it in. If it does not, the
     * customer supplies it during the journey — via the {@code EMAIL_OTP} step or the
     * questionnaire (task 8.22).
     *
     * <p>And critically: <strong>an email passed here is NOT yet verified.</strong> It
     * becomes a verified contact only when the {@code EMAIL_OTP} step passes for it. Until
     * then it is an unverified claim, and it is stored encrypted and hashed — never in
     * plaintext — so that a dump of the sessions table is not a mailing list.
     *
     * @param customerReference the bank's identifier for this customer
     * @param customerEmail     the customer's email, if the bank knows it, or null
     */
    public record CreateSession(
            @NotBlank(message = "customerReference is required — it is the bank's identifier "
                    + "for this customer and the platform enforces one active session per "
                    + "(tenant, customerReference)")
            @Size(max = 200, message = "customerReference must be at most 200 characters")
            String customerReference,

            @Email(message = "customerEmail must be a valid email address")
            @Size(max = 320, message = "customerEmail must be at most 320 characters")
            String customerEmail) {
    }

    /**
     * The handoff-code exchange request.
     *
     * <p><strong>THE CODE IS THE ONLY CREDENTIAL IN THIS REQUEST, AND IT IS CONSUMED BY
     * THIS REQUEST.</strong> There is no API key, no JWT and no session token — the customer
     * has none of those. The code IS the proof, and it is spent the moment it is accepted.
     *
     * <p>The code's own TTL (ten minutes) is enforced in the service, not here. The bean
     * validation below only guarantees the field is present and shaped like a code; whether
     * it is still valid is a question about the database, and the database is the only thing
     * that can answer it.
     *
     * @param handoffCode the code from the handoff URL
     */
    public record ExchangeHandoffCode(
            @NotBlank(message = "handoffCode is required")
            @Pattern(
                    regexp = "^[A-Za-z0-9_-]{16,128}$",
                    message = "handoffCode is not in the expected format")
            String handoffCode) {
    }
}
