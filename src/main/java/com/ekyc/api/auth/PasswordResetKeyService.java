package com.ekyc.api.auth;

import com.ekyc.api.auth.model.UserRole;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.UUID;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.Service;

/**
 * The ADMIN-ISSUED password reset key.
 *
 * <p><strong>THIS IS THE HALF OF THE FORGOT-PASSWORD FLOW THE USER DOES NOT DO THEMSELVES.</strong>
 * The platform's model is that everybody is looked after by the tier above them: the platform
 * administrator looks after the banks, and a bank's administrator looks after its own
 * makers and checkers. So when a maker cannot get into the system, they do not get a
 * password by mail — they get a KEY from their bank's administrator, and they type that key
 * into the reset page. The same is true one tier up: a tenant administrator who cannot get
 * in gets their key from the platform administrator.
 *
 * <p><strong>THE KEY IS THE SAME KIND OF THING AS THE RESET TOKEN, AND IT IS STORED THE SAME
 * WAY.</strong> Thirty-two bytes of {@code SecureRandom}, Base64-url encoded, and only its
 * SHA-256 hash is written to {@code auth.password_reset_tokens}. The plaintext is returned
 * ONCE, to the administrator, and it can never be recovered afterwards — which is the point:
 * a database that stores the key cannot be a source of keys.
 *
 * <p><strong>THE RULES ARE ENFORCED HERE, IN ONE PLACE, FOR BOTH TIERS.</strong> The
 * platform administrator may make a key for a tenant administrator and for nobody else; a
 * tenant administrator may make a key for a maker or a checker of their own bank and for
 * nobody else. Both tiers call {@link #issueResetKey}, and this class is what decides — so
 * the two tiers cannot drift apart, and a new tier cannot be added without this method
 * being asked the question.
 *
 * <p><strong>THE PREVIOUS UNUSED KEY IS INVALIDATED WHEN A NEW ONE IS ISSUED.</strong> Two
 * live keys for one person is two credentials, and the older one is the one that has been
 * lying around in an email or on a desk. So issuing a key retires the previous ones.
 */
@Service
public class PasswordResetKeyService {

    private static final Logger log = LoggerFactory.getLogger(PasswordResetKeyService.class);

    /**
     * The code for a refusal that the caller may not make a key for this person.
     *
     * <p><strong>A MACHINE CODE, BECAUSE THE CONSOLE HAS TO BRANCH ON IT.</strong> The
     * console renders this refusal in the bank's own language, and it cannot do that from a
     * sentence. The same reason {@code client.last_tenant_admin} and {@code auth.unknown_role}
     * carry codes.
     */
    public static final String RESET_KEY_NOT_PERMITTED_CODE = "auth.reset_key_not_permitted";

    /**
     * The roles a TENANT ADMINISTRATOR may make a key for.
     *
     * <p><strong>THE PEOPLE WHO WORK IN THE BANK, AND NOT THE PEOPLE WHO RUN IT.</strong> A
     * tenant administrator may hand a maker or a checker a way back into their account. They
     * may not do the same for another administrator — the bank's administrator tier is
     * answerable to the platform, and a bank administrator who could mint their own
     * colleagues' credentials could take the bank's four-eyes rule apart.
     */
    private static final List<UserRole> TENANT_ADMIN_MAY_RESET =
            List.of(UserRole.MAKER, UserRole.CHECKER);

    /**
     * The roles a PLATFORM ADMINISTRATOR may make a key for.
     *
     * <p><strong>THE TENANT ADMINISTRATORS, AND NOBODY ELSE.</strong> The platform tier
     * manages banks; a bank's own makers and checkers are that bank's business, and the
     * platform administrator is refused on the tenant's staff-management routes for exactly
     * that reason.
     */
    private static final List<UserRole> PLATFORM_ADMIN_MAY_RESET =
            List.of(UserRole.TENANT_ADMIN);

    /**
     * The target user, with the roles they hold.
     *
     * <p>Read inside the tenant scope, so the tenant's own policy applies and a caller
     * cannot read a user from another bank.
     */
    private static final String TARGET_SQL = """
            SELECT u.id, u.email, u.status, r.role
            FROM auth.users u
            LEFT JOIN auth.user_roles r ON r.user_id = u.id AND r.client_id = u.client_id
            WHERE u.id = ? AND u.client_id = ?
            """;

    private final JdbcTemplate authJdbcTemplate;

    private final AuthTenantScope tenantScope;

    private final AuthProperties properties;

    private final AuthService authService;

    public PasswordResetKeyService(
            @org.springframework.beans.factory.annotation.Qualifier("authJdbcTemplate")
            JdbcTemplate authJdbcTemplate,
            AuthTenantScope tenantScope,
            AuthProperties properties,
            AuthService authService) {
        this.authJdbcTemplate = authJdbcTemplate;
        this.tenantScope = tenantScope;
        this.properties = properties;
        this.authService = authService;
    }

    /**
     * How long an admin-issued reset key stays usable.
     *
     * <p><strong>EXPOSED SO THE CALLER CAN STATE IT, NOT TO DUPLICATE THE RULE.</strong> The
     * expiry is written by {@link #issueResetKey} from this same value, so the console shows
     * what was actually stored rather than what it hoped was stored.
     *
     * @return the key's lifetime
     */
    public Duration resetKeyTtl() {
        return properties.getPasswordResetTokenTtl();
    }

    /**
     * Issues a reset key for a named user, on behalf of a named administrator.
     *
     * <p><strong>THE TIER DECIDES WHO MAY BE RESET, AND THE DECISION IS HERE.</strong>
     * {@code callerIsPlatformAdmin} and {@code callerIsTenantAdmin} are the two facts about
     * the caller, and {@code targetRoles} are the facts about the person being reset. The
     * rules are:
     *
     * <ul>
     *   <li>A <strong>platform administrator</strong> may make a key for a
     *       <strong>tenant administrator</strong> — and for nothing else.</li>
     *   <li>A <strong>tenant administrator</strong> may make a key for a
     *       <strong>maker or a checker</strong> of their own bank — and for nothing else.</li>
     * </ul>
     *
     * <p><strong>AND THE TARGET MUST BE AT THE TENANT THE KEY IS BEING ISSUED FOR.</strong> The
     * tenant administrator's key is issued inside their own tenant's scope, so the target
     * read goes through that tenant's row-level security policy — a target from another
     * bank is not merely refused, it is not even visible. The platform administrator's key
     * names the tenant in the path, because naming a tenant is the platform tier's job.
     *
     * <p><strong>A KEY IS ISSUED FOR AN ACTIVE USER ONLY.</strong> A deactivated user cannot
     * sign in, so a key that could reset their password would be a key that could restore a
     * leaver's access — which is the opposite of what deactivation is for.
     *
     * <p><strong>THE PREVIOUS UNUSED KEYS ARE RETIRED IN THE SAME SCOPE.</strong> The
     * invalidation and the insert happen together, so there is never a moment when the
     * person holds two live keys.
     *
     * @param clientId             the tenant the key is issued for
     * @param targetUserId         the person who will use the key
     * @param callerUserId         the administrator issuing it, for the log
     * @param callerIsPlatformAdmin whether the caller is the platform tier
     * @param callerIsTenantAdmin  whether the caller administers the tenant
     * @return the key, with the details the console shows
     */
    public IssuedResetKey issueResetKey(UUID clientId, UUID targetUserId, UUID callerUserId,
            boolean callerIsPlatformAdmin, boolean callerIsTenantAdmin) {

        Target target = readTarget(clientId, targetUserId);

        if (target == null) {
            // The user is not at this tenant. The platform administrator names the tenant
            // in the path, so this is a mistake on their side; the tenant administrator
            // cannot see the row at all, so it is a cross-tenant attempt they made.
            log.warn("User {} asked for a reset key for user {} at tenant {}, who is not "
                    + "there", callerUserId, targetUserId, clientId);
            throw new AuthExceptions.Forbidden(
                    "That user does not belong to this tenant.");
        }

        if (!"ACTIVE".equals(target.status())) {
            log.warn("User {} asked for a reset key for the deactivated user {} at tenant {}",
                    callerUserId, targetUserId, clientId);
            throw new AuthExceptions.Unprocessable(
                    RESET_KEY_NOT_PERMITTED_CODE,
                    "That user is no longer active, so their password cannot be reset.",
                    java.util.Map.of("userId", targetUserId.toString()));
        }

        requirePermitted(callerUserId, clientId, target, callerIsPlatformAdmin,
                callerIsTenantAdmin);

        Instant now = Instant.now();
        Instant expiresAt = now.plus(resetKeyTtl());

        String plaintext = AuthService.generateToken();

        tenantScope.inScope(clientId, () -> {
            // THE PREVIOUS KEYS ARE RETIRED FIRST.
            //
            // A key is a credential. Two live keys for one person means the older one — the
            // one that has been sitting in a mailbox or on a desk for a week — is still a
            // way into the account. So issuing a key retires the ones it replaces, and the
            // retirement happens in the same scope as the insert, so there is never a
            // moment when both are live.
            authJdbcTemplate.update("""
                    UPDATE auth.password_reset_tokens
                    SET used_at = ?
                    WHERE client_id = ? AND user_id = ? AND used_at IS NULL
                    """, Timestamp.from(now), clientId, targetUserId);

            authJdbcTemplate.update("""
                    INSERT INTO auth.password_reset_tokens
                        (client_id, user_id, token_hash, expires_at, created_at)
                    VALUES (?, ?, ?, ?, ?)
                    """, clientId, targetUserId, AuthService.hashToken(plaintext),
                    Timestamp.from(expiresAt), Timestamp.from(now));

            return null;
        });

        log.info("A password reset key was issued for user {} at tenant {} by user {}",
                targetUserId, clientId, callerUserId);

        return new IssuedResetKey(
                targetUserId,
                target.email(),
                target.roles(),
                plaintext,
                expiresAt);
    }

    /**
     * Refuses a caller who may not make a key for this person.
     *
     * <p><strong>THE REFUSAL SAYS WHO MAY, WITHOUT SAYING WHO EXISTS.</strong> The message
     * names the tier that is allowed to do this and no more — it does not confirm that the
     * target exists, because the caller has already been told the target exists by the fact
     * that the target was in the list they were looking at.
     *
     * @param callerUserId         the caller
     * @param clientId             the tenant
     * @param target               the person who would be reset
     * @param callerIsPlatformAdmin whether the caller is the platform tier
     * @param callerIsTenantAdmin  whether the caller administers the tenant
     */
    private void requirePermitted(UUID callerUserId, UUID clientId, Target target,
            boolean callerIsPlatformAdmin, boolean callerIsTenantAdmin) {

        if (callerIsPlatformAdmin) {
            for (UserRole role : target.roles()) {
                if (PLATFORM_ADMIN_MAY_RESET.contains(role)) {
                    return;
                }
            }

            log.warn("Platform administrator {} asked for a reset key for user {} at tenant "
                    + "{}, who is not a tenant administrator", callerUserId, target.id(),
                    clientId);
            throw new AuthExceptions.Unprocessable(
                    RESET_KEY_NOT_PERMITTED_CODE,
                    "A platform administrator may issue a password reset key for a tenant "
                            + "administrator only.",
                    java.util.Map.of("requiredRole", UserRole.TENANT_ADMIN.code()));
        }

        if (callerIsTenantAdmin) {
            for (UserRole role : target.roles()) {
                if (TENANT_ADMIN_MAY_RESET.contains(role)) {
                    return;
                }
            }

            log.warn("Tenant administrator {} asked for a reset key for user {} at tenant {}, "
                    + "who is not a maker or a checker", callerUserId, target.id(), clientId);
            throw new AuthExceptions.Unprocessable(
                    RESET_KEY_NOT_PERMITTED_CODE,
                    "A tenant administrator may issue a password reset key for a maker or a "
                            + "checker only.",
                    java.util.Map.of("requiredRole", UserRole.MAKER.code()));
        }

        log.warn("User {} asked for a reset key without an administrative role",
                callerUserId);
        throw new AuthExceptions.Forbidden(
                "Only an administrator may issue a password reset key.");
    }

    /**
     * Reads the target user and the roles they hold.
     *
     * <p><strong>INSIDE THE TENANT SCOPE, SO THE POLICY DECIDES WHAT IS VISIBLE.</strong> A
     * tenant administrator asking about another bank's user gets no row — not a refused
     * row, no row — because the query runs under the tenant's own policy.
     *
     * @param clientId     the tenant
     * @param targetUserId the person
     * @return the target, or null when there is none
     */
    private Target readTarget(UUID clientId, UUID targetUserId) {
        return tenantScope.inScope(clientId, () -> {
            java.util.Map<UUID, Target> byId = new java.util.LinkedHashMap<>();

            authJdbcTemplate.query(TARGET_SQL, resultSet -> {
                UUID id = resultSet.getObject("id", UUID.class);
                if (!byId.containsKey(id)) {
                    byId.put(id, new Target(id, resultSet.getString("email"),
                            resultSet.getString("status"), new java.util.ArrayList<>()));
                }
                String role = resultSet.getString("role");
                if (role != null) {
                    byId.get(id).roles().add(UserRole.valueOf(role));
                }
            }, targetUserId, clientId);

            return byId.get(targetUserId);
        });
    }

    /**
     * The person a key is being made for.
     *
     * @param id     the user's identifier
     * @param email  the login address
     * @param status ACTIVE or DEACTIVATED
     * @param roles  the roles they hold
     */
    public record Target(UUID id, String email, String status, List<UserRole> roles) {
    }

    /**
     * A key that was issued.
     *
     * <p><strong>THE KEY IS HERE, AND IT IS SHOWN ONCE.</strong> Only its hash is stored, so
     * it cannot be recovered afterwards. The administrator hands it over personally.
     *
     * @param userId    the person the key is for
     * @param email     their login address
     * @param roles     the roles they hold
     * @param key       the PLAINTEXT reset key
     * @param expiresAt when the key stops being acceptable
     */
    public record IssuedResetKey(
            UUID userId,
            String email,
            List<UserRole> roles,
            String key,
            Instant expiresAt) {
    }

    /**
     * Whether the caller is the platform tier.
     *
     * <p><strong>THE STORED ROWS, NEVER THE TOKEN.</strong> The token's roles are a snapshot
     * from the moment it was issued, so a check that read them would honour a revoked
     * platform-admin role until the token expired.
     *
     * @param userId the caller
     * @return whether they are a platform administrator
     */
    public boolean isPlatformAdmin(UUID userId) {
        return authService.isPlatformAdmin(userId);
    }
}
