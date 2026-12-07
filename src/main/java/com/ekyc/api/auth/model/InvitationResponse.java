package com.ekyc.api.auth.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;

/**
 * What an issued invitation returns.
 *
 * <p><strong>THE TOKEN IS IN THE RESPONSE, AND THAT IS A DELIBERATE, TEMPORARY
 * DECISION.</strong> There is no email provider on this platform yet — that is task 10.4,
 * and it belongs to another owner. The invitation token is a credential, and a credential
 * that is written to a file, a ticket or a chat message is a credential that leaks.
 *
 * <p>So the token is returned ONCE, to the administrator who asked for the invitation, and
 * the pilot operating procedure says plainly that it must be handed to the invitee
 * personally and never pasted into a ticket. The day the email provider lands, this
 * response stops carrying the token and the invitation goes to the address on its own —
 * and the field goes with it, because a response that still carried it would be a second
 * copy of a credential that had already been delivered.
 *
 * <p><strong>THE INVITATION IS NOT A PASSWORD AND THE PERSON IS NOT A USER YET.</strong>
 * No user row exists until the invitee accepts, and the role in this response is the role
 * the invitation NAMES — not a role the invitee holds, because they hold none until they
 * accept. The distinction matters to anybody reading the response: "CHECKER" here means
 * "CHECKER once accepted", and until then the token is the only thing that exists.
 *
 * <p><strong>THE EXPIRY IS IN THE RESPONSE SO THE ADMINISTRATOR CAN SAY IT OUT LOUD.</strong>
 * An invitation that is valid for seven days and one that is valid for seven hours are
 * different operational commitments, and the administrator is the only person who can
 * chase the invitee.
 *
 * @param email      the address that was invited
 * @param role       the role the invitation names
 * @param token      the PLAINTEXT invitation token — shown once, never again
 * @param expiresAt  when the invitation stops being usable
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record InvitationResponse(
        String email,
        String role,
        String token,
        Instant expiresAt) {
}
