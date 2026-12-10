package com.ekyc.api.auth.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import java.util.UUID;

/**
 * The login request.
 *
 * <p><strong>THE TENANT IS RESOLVED FROM THE EMAIL, NOT SUPPLIED — BUT IT MAY STILL BE
 * SUPPLIED.</strong>
 *
 * <p>{@code clientId} is optional. When it is present the request takes the exact-tenant
 * path ({@code auth.resolve_login_user(clientId, email)}), which is what V7 built and what
 * the platform's own integration tests use. When it is absent the tenant is resolved from
 * the email address by {@code auth.resolve_login_by_email}.
 *
 * <p><strong>WHY THE EMAIL-ONLY PATH IS SAFE.</strong> {@code auth.users} is {@code UNIQUE
 * (client_id, email)} — NOT {@code UNIQUE (email)} — so in principle the same address may
 * exist at two tenants. The operational rule is that one email belongs to one bank: a
 * branch transfer is handled by that bank's admin (a branch is not a tenant, so the staff
 * row's {@code client_id} does not change), and a leaver is removed from the staff list by
 * the admin, which sets {@code status = 'DEACTIVATED'}.
 *
 * <p>So the uniqueness of an email across tenants is an operational invariant the platform
 * ENFORCES rather than an accident. The resolution honours it in three ways:
 *
 * <ul>
 *   <li>the lookup joins {@code client.clients}, so a user whose tenant no longer exists is
 *       not resolvable at all;</li>
 *   <li>the lookup filters {@code status = 'ACTIVE'}, so a deactivated user is not
 *       resolvable;</li>
 *   <li>the lookup returns at most TWO rows, and two rows means the email is ambiguous —
 *       in which case the login is REFUSED with the same generic invalid-credentials error
 *       as an unknown address, because a message saying "this email exists at several
 *       banks" would be an enumeration oracle.</li>
 * </ul>
 *
 * <p>The refusal is the safety net that turns a violated operational rule into a failed
 * login rather than a wrong-tenant login.
 *
 * @param clientId the tenant being signed in to, or null to resolve it from the email
 * @param email    the login address
 * @param password the password as presented
 */
public record LoginRequest(
        UUID clientId,
        @NotBlank @Email String email,
        @NotBlank String password) {
}
