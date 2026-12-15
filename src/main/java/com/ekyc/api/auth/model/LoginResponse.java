package com.ekyc.api.auth.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.util.List;

/**
 * What a successful login returns.
 *
 * <p><strong>THIS RECORD IS THE REASON THE SPEC SAYS "a dedicated response DTO".</strong>
 *
 * <p>It carries exactly three things: the access token, the refresh token, and whether the
 * user must change their password. It does NOT carry the user, and it does NOT carry the
 * password hash — because a serialised {@link User} would put an Argon2id hash on the wire,
 * and a hash on the wire is a credential on the wire.
 *
 * <p><strong>WHY {@code mustChangePassword} IS IN THE RESPONSE RATHER THAN ONLY IN THE
 * TOKEN.</strong> The dashboard needs to know it must show the change-password page and
 * block every other route. It could read that from a claim on the access token — but the
 * flag is about the SESSION, and the session outlives the token: a user whose 15-minute
 * token expires and is refreshed must still be told to change their password. Putting it on
 * the response makes the contract explicit at the moment it matters, and putting it in the
 * token as well makes it available to a middleware that has only the token.
 *
 * <p><strong>AND THE HEADER'S FACTS ARE HERE, ADDITIVELY.</strong> The dashboard header
 * says who the signed-in person is: their role, their bank, and — for a maker or a
 * checker — the branch they work at. Those facts are on this response as well as on the
 * current-user endpoint, so the header can be drawn the moment the console opens rather
 * than after a second round trip.
 *
 * <p><strong>NOTHING HERE IS REMOVED OR RENAMED.</strong> The six fields this record
 * already carried are still carried, with the same names and the same meanings. The new
 * ones are additions, so an older client that reads this response keeps working.
 *
 * <p><strong>AND THE BRANCH IS A NAME AND A CODE, NOT A LABEL.</strong> The header draws
 * "Rangpur Sadar Branch (BR002)" — the name in the bank's own words, and the code in
 * brackets, because the code is what a case carries and what a person quotes when they
 * ask which queue they work. A branch with no code shows only its name.
 *
 * @param accessToken        the short-lived staff JWT
 * @param refreshToken       the long-lived opaque refresh token
 * @param mustChangePassword true when the user must set their own password before doing
 *                            anything else
 * @param expiresInSeconds   the access token's lifetime, so the client knows when to refresh
 * @param roles              the roles the user holds — for the dashboard's own use, not for
 *                            authorisation
 * @param email              the address the session belongs to
 * @param roleLabel          the first role's friendly name, e.g. {@code Bank Admin}, or null
 * @param tenantName         the bank's display name, or null for a platform administrator
 * @param branchCode         the branch's code, or null when they are at no branch
 * @param branchName         the branch's name, or null
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record LoginResponse(
        String accessToken,
        String refreshToken,
        boolean mustChangePassword,
        long expiresInSeconds,
        List<String> roles,
        String email,
        String roleLabel,
        String tenantName,
        String branchCode,
        String branchName) {

    /**
     * The response this record grew out of.
     *
     * <p><strong>THE OLD SHAPE IS STILL REACHABLE, SO NOTHING BREAKS.</strong> Every place
     * that builds a login response and does not know about the header's facts — a test, a
     * token refresh, an invitation accepted — still constructs it the old way, and gets a
     * response with no role label, no bank name and no branch. That is the correct answer
     * for those callers: they have not asked who the person is.
     *
     * @param accessToken        the short-lived staff JWT
     * @param refreshToken       the long-lived opaque refresh token
     * @param mustChangePassword true when the password must be changed first
     * @param expiresInSeconds   the access token's lifetime
     * @param roles              the roles the user holds
     * @param email              the address the session belongs to
     * @return the response
     */
    public LoginResponse(String accessToken, String refreshToken, boolean mustChangePassword,
            long expiresInSeconds, List<String> roles, String email) {
        this(accessToken, refreshToken, mustChangePassword, expiresInSeconds, roles, email,
                null, null, null, null);
    }
}
