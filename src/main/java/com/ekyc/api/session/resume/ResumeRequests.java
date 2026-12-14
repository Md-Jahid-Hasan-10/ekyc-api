package com.ekyc.api.session.resume;

import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.Size;
import java.util.UUID;

/**
 * The resume endpoint's request bodies.
 *
 * <p><strong>THREE REQUESTS, THREE DIFFERENT THINGS THE CUSTOMER CAN PRESENT.</strong>
 *
 * <ul>
 *   <li>{@link RequestResumeCode} — a phone number, and nothing else. It starts the
 *       fallback conversation.</li>
 *   <li>{@link VerifyResumeCode} — a phone number and a code. It completes the fallback
 *       conversation.</li>
 *   <li>{@link RedeemResumeToken} — a resume token. It completes the link path.</li>
 * </ul>
 *
 * <p><strong>THEY ARE SEPARATE TYPES, AND THE FIELDS ARE DELIBERATELY NOT OPTIONAL ON THE
 * SAME TYPE.</strong> One request type with three nullable fields would let a caller send
 * a body with no credential at all and have the service decide what that means — and a
 * "decision" about what a missing credential means is exactly where an enumeration oracle
 * would be written. Separate types make an incomplete request a validation failure at the
 * edge, where it belongs.
 *
 * <p><strong>THE PHONE NUMBER ALONE IS NOT A CREDENTIAL, AND THE TYPE SAYS SO.</strong>
 * {@link RequestResumeCode} carries a phone number and no code, and it can only ever
 * START a conversation — it never resumes anything. Scenario #7 says a phone number alone
 * is refused; here the refusal is structural rather than a rule the service has to
 * remember to enforce.
 */
public final class ResumeRequests {

    private ResumeRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The request for a resume code.
     *
     * <p><strong>IT CARRIES A PHONE NUMBER AND NOTHING ELSE, AND IT CANNOT RESUME
     * ANYTHING.</strong> It asks the platform to send a code. The reply says a code was
     * sent, whether or not one was — because saying otherwise would tell a caller whether
     * the number is bound to a live session (scenario #22).
     *
     * @param phoneNumber the number, as the customer typed it
     */
    public record RequestResumeCode(
            @NotBlank(message = "phoneNumber is required")
            @Size(max = 32, message = "phoneNumber must be at most 32 characters")
            String phoneNumber) {
    }

    /**
     * The request that submits a resume code.
     *
     * <p><strong>THE CODE'S PATTERN IS DELIBERATELY LOOSE.</strong> It is {@code \d{4,10}}
     * rather than {@code \d{6}}, for the same reason the OTP step's is: the code length is
     * a configuration value, and the length the customer was asked for is not necessarily
     * six. The pattern's job is to reject something that is obviously not a code, so the
     * service is not asked to hash a paragraph.
     *
     * @param phoneNumber the number, as the customer typed it
     * @param code        the code, as the customer typed it
     */
    public record VerifyResumeCode(
            @NotBlank(message = "phoneNumber is required")
            @Size(max = 32, message = "phoneNumber must be at most 32 characters")
            String phoneNumber,
            @NotBlank(message = "code is required")
            @Size(max = 32, message = "code must be at most 32 characters")
            String code) {
    }

    /**
     * The request that redeems a resume token.
     *
     * <p><strong>THE TOKEN IS 43 CHARACTERS OF URL-SAFE BASE64, AND THE SIZE LIMIT IS
     * LOOSE ON PURPOSE.</strong> Thirty-two random bytes encode to 43 characters, so a
     * limit of 128 admits the real token with room to spare and rejects a paragraph. The
     * limit is not 43: a future change to the token's length would then need this
     * annotation changed too, and the two would drift.
     *
     * @param token the resume token, from the link the customer clicked
     */
    public record RedeemResumeToken(
            @NotBlank(message = "token is required")
            @Size(max = 128, message = "token must be at most 128 characters")
            String token) {
    }

    /**
     * The request that asks which banks a number has an application in.
     *
     * <p><strong>IT CARRIES A CODE, AND THE CODE IS THE PROOF.</strong> This request asks
     * the platform to name the banks a number is known to — and that answer is an oracle if
     * it is given to anyone who merely knows the number. So the number alone is not enough:
     * the caller must also present the code that was sent to that number.
     *
     * @param phoneNumber the number, as the customer typed it
     * @param code        the code, as the customer typed it
     */
    public record RequestResumeChoices(
            @NotBlank(message = "phoneNumber is required")
            @Size(max = 32, message = "phoneNumber must be at most 32 characters")
            String phoneNumber,
            @NotBlank(message = "code is required")
            @Size(max = 32, message = "code must be at most 32 characters")
            String code) {
    }

    /**
     * The request that continues a journey in a bank the customer chose.
     *
     * <p><strong>THE CHOSEN BANK IS OPTIONAL, AND IT NARROWS RATHER THAN WIDENS.</strong> A
     * number with one live application needs no choice, so the field may be absent — and
     * the platform then continues the newest live journey. When it is present it selects
     * WHICH of the number's own applications is continued; it cannot reach an application
     * the number was not already bound to.
     *
     * @param phoneNumber the number, as the customer typed it
     * @param code        the code, as the customer typed it
     * @param clientId    the bank the customer chose, or null when there was no choice
     */
    public record ContinueInBank(
            @NotBlank(message = "phoneNumber is required")
            @Size(max = 32, message = "phoneNumber must be at most 32 characters")
            String phoneNumber,
            @NotBlank(message = "code is required")
            @Size(max = 32, message = "code must be at most 32 characters")
            String code,
            UUID clientId) {
    }
}
