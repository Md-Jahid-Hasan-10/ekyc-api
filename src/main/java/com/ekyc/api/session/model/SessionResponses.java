package com.ekyc.api.session.model;

import java.time.Instant;
import java.util.UUID;

/**
 * The session module's response bodies, in one file.
 *
 * <p><strong>THE CREATION RESPONSE CARRIES THE HANDOFF CODE, AND IT IS THE ONLY PLACE THE
 * CODE IS EVER VISIBLE.</strong> The platform stores only the code's SHA-256 hash, so it
 * cannot show the code a second time even if asked. A caller that does not save this
 * response has to create another session.
 *
 * <p><strong>THE EXCHANGE RESPONSE CARRIES THE SESSION TOKEN, AND IT IS THE ONLY PLACE THE
 * TOKEN IS EVER VISIBLE.</strong> Same reasoning, same consequence: the platform stores only
 * the hash, so this response is the one chance the caller has to capture it.
 */
public final class SessionResponses {

    private SessionResponses() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The created session, as the bank sees it.
     *
     * <p><strong>THE SESSION TOKEN IS NOT IN THIS RESPONSE.</strong> The bank does not need
     * it and must not have it: the token authorises the <em>customer</em>, and the bank is
     * not the customer. The bank gets the {@code handoffUrl} and the {@code handoffCode},
     * which it passes to the customer; the customer exchanges the code for the token
     * themselves.
     *
     * <p>That separation is the point of the handoff code. If the bank held the session
     * token, the bank could act as the customer — and a bank that can act as its own
     * customer is a bank that can complete a KYC on someone's behalf without that
     * someone.
     *
     * @param sessionId   the session's identifier
     * @param handoffUrl  the URL the customer opens
     * @param handoffCode the code, shown exactly once
     * @param expiresAt   when the session expires
     */
    public record CreatedSession(
            UUID sessionId,
            String handoffUrl,
            String handoffCode,
            Instant expiresAt) {
    }

    /**
     * The exchanged session, as the customer sees it.
     *
     * <p><strong>THE TOKEN IS IN THIS RECORD AND NOWHERE ELSE.</strong> The platform holds
     * only its SHA-256 hash, so the token cannot be shown again, and the customer who
     * loses it must go through the resume flow (task 8.4) rather than asking for a
     * replacement.
     *
     * @param sessionToken the token, shown exactly once
     * @param session      the session it belongs to
     */
    public record ExchangedSession(
            String sessionToken,
            SessionView session) {
    }

    /**
     * The session, without any credential.
     *
     * <p><strong>THIS TYPE CARRIES NO TOKEN, NO HASH AND NO HANDSHAFF CODE.</strong> It is
     * the shape a session takes in every response that is not the one moment a credential
     * is issued, and it is deliberately a different type from the two above so that a
     * credential cannot be added to it by accident.
     *
     * @param sessionId          the session's identifier
     * @param customerReference  the bank's identifier for the customer
     * @param status             the session's status
     * @param currentStep        the step the customer is on, or null before the first step
     * @param currentStepIndex   the index of that step
     * @param configVersionId    the pinned configuration version
     * @param expiresAt          when the session expires
     * @param createdAt          when the session was created
     */
    public record SessionView(
            UUID sessionId,
            String customerReference,
            String status,
            String currentStep,
            int currentStepIndex,
            UUID configVersionId,
            Instant expiresAt,
            Instant createdAt) {
    }

    /**
     * The submitted session, as the customer sees it.
     *
     * <p><strong>THIS IS THE SHAPE THE FRONTEND ALREADY EXPECTS.</strong>
     * {@code ekyc-web}'s {@code verifyApi.submitApplication()} declares
     * {@code SubmitResponse} with exactly these three fields — {@code recordId},
     * {@code status} and an optional {@code applicationId} — and the {@code SubmitStep}
     * screen was written against it. The route did not exist on this side, so the shape
     * was a contract with no implementation behind it. It is implemented here, in the
     * shape the client already speaks, rather than in a shape the client would have to be
     * changed to match.
     *
     * <p><strong>THE {@code recordId} IS THE SESSION'S ID.</strong> The bank's merged
     * record view keys on the session — {@code workflow.kyc_record_view} joins the
     * application onto the session and exposes the session's id as {@code session_id} —
     * and the frontend's own record list keys its rows on the same value. So the id the
     * customer is handed back is the id the bank's reviewer will see.
     *
     * <p><strong>AND THE STATUS IS THE CASE'S STATUS, NOT THE SESSION'S.</strong> After a
     * submission both say PENDING_MAKER, but the CASE's status is the one that will
     * change — PENDING_MAKER → PENDING_CHECKER → ACCEPTED — so it is the one the client
     * is told.
     *
     * @param recordId      the record's id — the session's id
     * @param status        the case's status
     * @param applicationId the case's id
     */
    public record SubmittedSession(
            UUID recordId,
            String status,
            UUID applicationId) {
    }
}
