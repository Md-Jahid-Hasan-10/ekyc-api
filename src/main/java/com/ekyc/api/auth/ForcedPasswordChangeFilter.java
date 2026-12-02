package com.ekyc.api.auth;

import com.ekyc.api.gateway.JwtAuthenticationFilter;
import com.ekyc.api.gateway.JwtSigningKey;
import io.jsonwebtoken.Claims;
import io.jsonwebtoken.JwtException;
import io.jsonwebtoken.Jwts;
import jakarta.servlet.FilterChain;
import jakarta.servlet.ServletException;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import java.io.IOException;
import java.util.List;
import java.util.Set;
import java.util.UUID;
import javax.crypto.SecretKey;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Component;
import org.springframework.web.filter.OncePerRequestFilter;

/**
 * Refuses a staff user who must change their password from doing anything except changing
 * it.
 *
 * <p><strong>WHY THE BACKEND ENFORCES THIS AND NOT ONLY THE FRONTEND.</strong>
 *
 * <p>MASTER.md's task 6.8 says: *"Enforce #3 in the router: a user with mustChangePassword
 * can reach ONLY the change-password route. Redirect everything else."* That is the right
 * instruction for the dashboard — the user must see a page that tells them what to do, not
 * a 403.
 *
 * <p>But the router is not a security control. It is JavaScript running in the user's own
 * browser, and the user — or an attacker with the user's token — does not have to use it.
 * A user who has been invited but has not set a password holds a valid access token with a
 * valid signature. Without this filter, that token could do everything an ordinary staff
 * token can do.
 *
 * <p><strong>WHY IT IS A FILTER AND NOT PART OF THE JWT AUTHENTICATION FILTER.</strong> The
 * JWT filter (task 4.6) answers "is this token valid?" — and a token for a user who must
 * change their password IS valid. The signature is good, the expiry is good, the version
 * matches. Refusing it there would make the token look invalid, and the dashboard would
 * show "sign in again" instead of "change your password" — which is the wrong message and
 * sends the user into a loop they cannot get out of, because the change-password route is
 * the one route they are allowed to reach.
 *
 * <p>So the two are separate concerns with separate answers:
 *
 * <ul>
 *   <li>The JWT filter: 401 "your token is not valid" — the token is bad.</li>
 *   <li>This filter: 403 "you must change your password" — the token is fine, the account
 *       is not ready.</li>
 * </ul>
 *
 * <p><strong>WHY IT READS THE CLAIM RATHER THAN THE DATABASE.</strong> The
 * {@code mustChangePassword} fact is on the token, so this filter needs no database round
 * trip and no tenant setting — it is a pure function of the token. The claim is set at
 * issue time by {@link JwtService}, and it is set FALSE on a password change, so the
 * token the user receives from the change-password endpoint is the one that lets them
 * through.
 *
 * <p><strong>WHY IT NEEDS THE CURRENT PASSWORD TO CHANGE IT.</strong> The change-password
 * endpoint requires the current password, and the user who has just been invited has NO
 * password — so they cannot change it. That is a real gap in the flow, and it is what the
 * {@code accept-invite} endpoint is for: the invitee sets their first password there, and
 * that path does not go through this filter.
 */
@Component
public class ForcedPasswordChangeFilter extends OncePerRequestFilter {

    private static final Logger log = LoggerFactory.getLogger(ForcedPasswordChangeFilter.class);

    /**
     * The claim carrying the flag.
     *
     * <p>The SAME name as the response field, so there is one word for the fact.
     */
    public static final String CLAIM_MUST_CHANGE_PASSWORD = "mustChangePassword";

    /**
     * The routes a user who must change their password may still reach.
     *
     * <p><strong>THE EXCEPTION IS EXACTLY THE CHANGE-PASSWORD ROUTE, AND NOTHING ELSE.</strong>
     * A broader exception list would be a hole: if the reset-password route were also
     * exempted, a locked-out user could use it to set a password — which is legitimate in
     * itself, but it means the "must change" state can be left by a path that was never
     * designed for it.
     */
    static final Set<String> ALLOWED_PATHS = Set.of(
            "/dashboard/v1/auth/change-password");

    private final com.ekyc.api.gateway.JwtProperties jwtProperties;

    public ForcedPasswordChangeFilter(com.ekyc.api.gateway.JwtProperties jwtProperties) {
        this.jwtProperties = jwtProperties;
    }

    @Override
    protected void doFilterInternal(HttpServletRequest request, HttpServletResponse response,
            FilterChain filterChain) throws ServletException, IOException {

        String path = request.getRequestURI();

        // Not a dashboard route. Nothing to do — the dashboard is the only audience that
        // has staff users.
        if (path == null || !path.startsWith("/dashboard/v1/")) {
            filterChain.doFilter(request, response);
            return;
        }

        // One of the routes the user IS allowed to reach.
        if (ALLOWED_PATHS.contains(path)) {
            filterChain.doFilter(request, response);
            return;
        }

        if (!mustChangePassword(request)) {
            filterChain.doFilter(request, response);
            return;
        }

        log.info("A staff user who must change their password was refused on {}", path);
        writeForbidden(response);
    }

    /**
     * Whether the request's token says the user must change their password.
     *
     * <p><strong>THE TOKEN IS READ AND VERIFIED, NOT DECODED.</strong> Decoding without
     * verifying would trust anything the caller sent — the flag would be whatever the
     * caller put in it. A caller who wanted to bypass the check would send
     * {@code mustChangePassword: false} in a forged token and be let through.
     *
     * <p>So the signature is checked, the issuer is required, and only then is the claim
     * read. A token that fails verification yields {@code false} — the filter does not
     * refuse on its own account, because the JWT filter has already refused it by then.
     * This filter only ever ADDS a restriction; it never grants one.
     *
     * @param request the request
     * @return true if the token is valid and says the password must change
     */
    private boolean mustChangePassword(HttpServletRequest request) {
        if (!jwtProperties.hasSecret()) {
            // Fail CLOSED — but the JWT filter will have refused the request already,
            // because it fails closed too. Nothing to add.
            return false;
        }

        String presented = request.getHeader(jwtProperties.getBearerHeader());
        if (presented == null || !presented.startsWith(jwtProperties.getBearerPrefix())) {
            return false;
        }

        String token = presented.substring(jwtProperties.getBearerPrefix().length()).trim();

        try {
            // HS256, pinned — the same key construction the issuer and the JWT filter
            // use. `Keys.hmacShaKeyFor` would pick the algorithm from the secret's
            // LENGTH, which means the algorithm would depend on a string nobody thinks
            // of as an algorithm selector.
            SecretKey key = JwtSigningKey.forSecret(jwtProperties.getSecret());

            Claims claims = Jwts.parser()
                    .verifyWith(key)
                    .requireIssuer(jwtProperties.getIssuer())
                    .build()
                    .parseSignedClaims(token)
                    .getPayload();

            Object value = claims.get(CLAIM_MUST_CHANGE_PASSWORD);
            return Boolean.TRUE.equals(value);

        } catch (JwtException | IllegalArgumentException exception) {
            // The JWT filter has already refused this request. Nothing to add here.
            return false;
        }
    }

    /**
     * Writes the 403.
     *
     * <p><strong>A DIFFERENT CODE FROM THE OTHER 403s, AND THAT IS THE POINT.</strong> The
     * gateway's own "you are not allowed to do this" is {@code auth.forbidden}. This one is
     * {@code auth.password_change_required} — so the dashboard can tell "you cannot do that"
     * from "you must change your password first" and send the user to the right page.
     *
     * <p>The distinction is safe to make because the caller has already proved who they
     * are: the token is valid.
     */
    private void writeForbidden(HttpServletResponse response) throws IOException {
        if (response.isCommitted()) {
            return;
        }

        response.setStatus(HttpServletResponse.SC_FORBIDDEN);
        response.setContentType("application/json");
        response.setCharacterEncoding("UTF-8");

        // THE ENVELOPE IS BUILT BY THE SHARED WRITER.
        //
        // It was written raw: `"requestId":%s`. A correlation id is a UUID, and a bare
        // UUID is not valid JSON — the value has to be a quoted string. The response was
        // therefore MALFORMED, and the failure was only visible to a client that tried to
        // parse it: Jackson rejected the body with "Unrecognized token 'b62d92c5'".
        //
        // A malformed error envelope is worse than no envelope: a client cannot even read
        // the error code, so it cannot tell the user to change their password — which is
        // the entire purpose of this response.
        String body = com.ekyc.api.common.ErrorEnvelopeWriter.errorBody(
                "auth.password_change_required",
                "You must change your password before you can do this.");

        response.getWriter().write(body);
    }
}
