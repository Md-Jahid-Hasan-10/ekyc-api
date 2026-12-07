package com.ekyc.api.workflow.model;

import com.ekyc.api.workflow.model.KycApplication.ReviewAction;
import jakarta.validation.constraints.NotNull;
import jakarta.validation.constraints.Size;

/**
 * What a reviewer sends when they decide a case.
 *
 * <p><strong>THE BODY CARRIES THE WHAT AND NEVER THE WHO.</strong> There is no reviewer
 * field, no actor field and no user field, and no role field either. The reviewer comes
 * from the token's {@code sub}, and the queue the reviewer acts in comes from where the
 * case is. An identity the caller supplies is an identity the caller chooses — and the
 * four-eyes rule is precisely about not letting the caller choose who decided.
 *
 * <p><strong>THE REASON CODE ARRIVES AS A STRING, NOT AS A {@link
 * com.ekyc.contracts.domain.ReasonCode}.</strong> {@code ReasonCode}'s Jackson creator
 * <em>throws</em> on an unknown code, which would surface as a 400
 * {@code request.malformed} — a malformed request. But an unrecognised reason code is not
 * a malformed request; it is a well-formed request carrying a value the platform does not
 * know, and the house answer for that is a 422 that names the legal values (the shape
 * {@code RecordController.list} uses for an unknown status). So the wire type is a string
 * and the controller converts it explicitly.
 */
public final class ReviewRequests {

    private ReviewRequests() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * A reviewer's decision on a case.
     *
     * @param action          what the reviewer did
     * @param reasonCode      the reason code, or null
     * @param comment         the reviewer's comment, or null
     * @param expectedVersion the version of the case the reviewer was looking at, or null
     *                        if the reviewer has not read the case
     */
    public record Decision(
            @NotNull ReviewAction action,
            String reasonCode,
            @Size(max = 4000) String comment,
            Integer expectedVersion) {
    }
}
