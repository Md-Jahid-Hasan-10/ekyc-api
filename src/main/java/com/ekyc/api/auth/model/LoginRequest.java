package com.ekyc.api.auth.model;

import jakarta.validation.constraints.Email;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotNull;
import java.util.UUID;

/**
 * The login request.
 *
 * <p><strong>WHY THE TENANT IS IN THE REQUEST AND NOT DERIVED FROM THE EMAIL.</strong>
 *
 * <p>{@code auth.users} is {@code UNIQUE (client_id, email)} — NOT {@code UNIQUE (email)}. The
 * same address may exist at two different tenants, and both users are real. So "log in as
 * alice@example.com" is not a complete request.
 *
 * <p>The two ways to fill the gap are both wrong:
 *
 * <ul>
 *   <li><strong>Search every tenant for the email.</strong> That is a cross-tenant
 *       authentication bug: alice at bank A authenticates as alice at bank B, and the
 *       session carries the wrong tenant. The RLS boundary is not a filter on the login
 *       path — the login path is what ESTABLISHES the tenant.</li>
 *   <li><strong>Take the first match.</strong> The same bug, non-deterministically.</li>
 * </ul>
 *
 * <p>So the tenant is a <strong>credential input</strong>: the caller states which tenant it
 * is signing in to, and the platform finds that user at that tenant and nowhere else. The
 * lookup function takes both arguments for exactly this reason.
 *
 * @param clientId the tenant being signed in to
 * @param email    the login address
 * @param password the password as presented
 */
public record LoginRequest(
        @NotNull UUID clientId,
        @NotBlank @Email String email,
        @NotBlank String password) {
}
