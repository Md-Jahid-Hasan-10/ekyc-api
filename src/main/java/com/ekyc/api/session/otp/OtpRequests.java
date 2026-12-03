package com.ekyc.api.session.otp;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;

/**
 * The OTP step's request bodies.
 *
 * <p><strong>THE TWO REQUESTS ARE SEPARATE TYPES, AND THE FIELD NAMES ARE DELIBERATELY
 * DIFFERENT.</strong> One takes a {@code phoneNumber} and the other takes an
 * {@code emailAddress}. A single request type with an optional contact field would let a
 * customer send {@code {"phoneNumber": "..."}} to the email endpoint and have it accepted
 * — and the enumeration guard would then be comparing an email address against a phone
 * number's hash, which is not a comparison that means anything.
 *
 * <p>The email is NOT annotated {@code @Email}. The platform validates the address itself,
 * in {@link ContactNormaliser}, and it does so with a deliberately different rule — a
 * plausibility check rather than the bean's. Two validators for one field would mean two
 * answers, and the customer would be told their address was invalid by one and valid by
 * the other depending on which ran first.
 */
public final class OtpRequests {

    private OtpRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The request to send a code to a phone number.
     *
     * @param phoneNumber the number, as the customer typed it
     */
    public record RequestPhoneOtp(
            @NotBlank(message = "phoneNumber is required")
            @Size(max = 32, message = "phoneNumber must be at most 32 characters")
            String phoneNumber) {
    }

    /**
     * The request to send a code to an email address.
     *
     * @param emailAddress the address, as the customer typed it
     */
    public record RequestEmailOtp(
            @NotBlank(message = "emailAddress is required")
            @Size(max = 320, message = "emailAddress must be at most 320 characters")
            String emailAddress) {
    }

    /**
     * The request to verify a submitted code.
     *
     * <p><strong>THE CODE IS SIX DIGITS, AND THE PATTERN SAYS SO.</strong> The pattern is
     * {@code \d{4,10}} rather than {@code \d{6}} because the platform's code length is a
     * configuration value — a tenant may tighten it, and the length a customer was asked
     * for is not necessarily six. The pattern's job is to reject something that is
     * obviously not a code, so that the service is not asked to hash a paragraph.
     *
     * @param code the code, as the customer typed it
     */
    public record VerifyOtp(
            @NotBlank(message = "code is required")
            @Size(max = 32, message = "code must be at most 32 characters")
            String code) {
    }
}
