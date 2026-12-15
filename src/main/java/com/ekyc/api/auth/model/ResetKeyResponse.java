package com.ekyc.api.auth.model;

import com.fasterxml.jackson.annotation.JsonInclude;
import java.time.Instant;
import java.util.List;

/**
 * What an issued password reset key returns.
 *
 * <p><strong>THE KEY IS IN THE RESPONSE, AND IT IS SHOWN ONCE.</strong> There is no email
 * provider on this platform yet, so the key is handed over by the administrator to the
 * person who needs it. Only the key's hash is stored, so it cannot be shown again, and a
 * response that carried it a second time would be a second copy of a live credential.
 *
 * <p><strong>THE PERSON IS NAMED, BECAUSE THE ADMINISTRATOR IS ABOUT TO HAND IT OVER.</strong>
 * The administrator has to say to somebody "this is yours" — so the response carries the
 * name and the address, and the console shows them beside the key. A key with no name
 * beside it is a key somebody will hand to the wrong person.
 *
 * <p><strong>THE EXPIRY IS IN THE RESPONSE SO THE ADMINISTRATOR CAN SAY IT OUT LOUD.</strong>
 * A key that is valid for thirty minutes and one that is valid for a week are different
 * operational commitments, and the administrator is the only person who can chase the
 * person who holds it.
 *
 * <p><strong>THE ROLES ARE IN THE RESPONSE SO THE CONSOLE CAN LABEL THE ROW.</strong> The
 * person holding the key is a maker, a checker or a tenant administrator, and the console
 * shows which — the same labels the staff list already shows.
 *
 * @param userId    the person the key is for
 * @param email     the login address of that person
 * @param roles     the roles that person holds
 * @param key       the PLAINTEXT reset key — shown once, never again
 * @param expiresAt when the key stops being usable
 */
@JsonInclude(JsonInclude.Include.ALWAYS)
public record ResetKeyResponse(
        String userId,
        String email,
        List<String> roles,
        String key,
        Instant expiresAt) {
}
