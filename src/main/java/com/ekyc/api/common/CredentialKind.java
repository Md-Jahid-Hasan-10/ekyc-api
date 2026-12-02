package com.ekyc.api.common;

import java.util.Collection;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.GrantedAuthority;

/**
 * WHICH CREDENTIAL MADE THE CALL.
 *
 * <p><strong>THE TENANT DOES NOT SAY WHO THE CALLER IS — THE CREDENTIAL DOES.</strong> Both
 * the API key filter and the JWT filter place a {@link TenantContextInterceptor.TenantIdentity}
 * on the authentication, and that identity carries the TENANT and the ENVIRONMENT. It says
 * nothing about the KIND of credential, because the tenant is deliberately the same whoever
 * calls. So the principal alone cannot distinguish "a bank server publishing a config
 * version" from "a person in the bank's admin console changing a policy".
 *
 * <p><strong>WHY THE TRAIL NEEDS THE DISTINCTION.</strong> The audit trail records WHO made a
 * change. When the answer is always "a staff user" then a publish made by the bank's own
 * server is recorded as a person's act — which is a false record, and the trail's whole
 * value is that it does not contain false records. The enum {@code ActorType} already
 * distinguishes the two; what was missing was the fact that connects a request to one.
 *
 * <p><strong>WHY IT IS AN AUTHORITY AND NOT A NEW PRINCIPAL TYPE.</strong> The
 * {@code Authentication}'s authorities are Spring Security's own vocabulary for "what kind
 * of caller is this", and the token is already built in each filter. Adding one authority
 * changes nothing about the principal — so the tenant interceptor, the rate limiter, the
 * frame-ancestors interceptor and the auth controller, all of which read the principal, keep
 * working exactly as they do. A new principal type would have meant touching every one of
 * them, and every one of them would have had to learn a second shape for "the tenant".
 *
 * <p><strong>WHY AN AUTHORITY RATHER THAN A HEADER OR A PARAMETER.</strong> A header is
 * chosen by the caller, and a caller that can name its own actor can attribute a change to
 * somebody else. The authority is set by the filter that verified the credential, so it is
 * a fact about the credential rather than a claim by the caller.
 */
public enum CredentialKind {

    /** The bank's server-to-server API key. */
    API_KEY,

    /** A staff member's JWT — a named person. */
    STAFF_USER,

    /** A customer's session token. */
    SESSION_TOKEN,

    /** The platform itself — a scheduled sweep, a migration. */
    SYSTEM;

    /**
     * The authority string this kind is granted as.
     *
     * <p>Prefixed so it cannot collide with a Spring Security role authority
     * ({@code ROLE_...}), and namespaced so it cannot collide with anything else the
     * platform grants later.
     *
     * @return the authority string
     */
    public String authority() {
        return "CREDENTIAL_" + name();
    }

    /**
     * The authority object for this kind.
     *
     * @return the authority
     */
    public GrantedAuthority asAuthority() {
        return new org.springframework.security.core.authority.SimpleGrantedAuthority(
                authority());
    }

    /**
     * The kind of credential behind an authentication, or null when it cannot be told.
     *
     * <p><strong>NULL IS A POSSIBLE ANSWER, AND THAT IS THE POINT.</strong> An
     * authentication with no credential authority was not produced by any of the platform's
     * filters — it is a test's authentication, or an authentication some other component
     * built. The caller decides what to do with that; this method does not guess, because a
     * guess here would put a false actor in the audit trail, which is the exact defect this
     * type exists to remove.
     *
     * @param authentication the authentication
     * @return the kind, or null
     */
    public static CredentialKind of(Authentication authentication) {
        if (authentication == null) {
            return null;
        }
        return of(authentication.getAuthorities());
    }

    /**
     * The kind of credential behind a set of authorities, or null when it cannot be told.
     *
     * @param authorities the authorities
     * @return the kind, or null
     */
    public static CredentialKind of(Collection<? extends GrantedAuthority> authorities) {
        if (authorities == null) {
            return null;
        }
        for (GrantedAuthority authority : authorities) {
            if (authority == null || authority.getAuthority() == null) {
                continue;
            }
            String name = authority.getAuthority();
            for (CredentialKind kind : values()) {
                if (kind.authority().equals(name)) {
                    return kind;
                }
            }
        }
        return null;
    }
}
