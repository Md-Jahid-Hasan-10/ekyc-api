package com.ekyc.api.common;

import static org.assertj.core.api.Assertions.assertThat;

import java.util.List;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.Authentication;
import org.springframework.security.core.authority.SimpleGrantedAuthority;

/**
 * Proves that the credential kind can be read back off an authentication.
 *
 * <p><strong>WHY A UNIT TEST AND NOT AN INTEGRATION TEST.</strong> The thing being guarded
 * is a fact about a set of strings and a lookup — "the authority this filter granted is
 * the one that reads back as this kind". That is a pure function, and the right size for a
 * pure function is a test that calls it. The integration test
 * ({@code ClientModuleIT#theAuditRowRecordsTheCredentialThatMadeTheChange}) proves the
 * WHOLE chain end to end — filter, authority, audit row — and this test proves the pieces
 * so that a failure in the chain can be localised.
 */
class CredentialKindTest {

    @Test
    @DisplayName("the kind is read back from the authority the filter granted")
    void theKindIsReadBackFromTheAuthority() {
        Authentication authentication = new UsernamePasswordAuthenticationToken(
                "principal", null, List.of(CredentialKind.API_KEY.asAuthority()));

        assertThat(CredentialKind.of(authentication)).isEqualTo(CredentialKind.API_KEY);
    }

    @Test
    @DisplayName("each kind has its OWN authority — they cannot be confused")
    void eachKindHasItsOwnAuthority() {
        assertThat(CredentialKind.API_KEY.authority())
                .isNotEqualTo(CredentialKind.STAFF_USER.authority());
        assertThat(CredentialKind.STAFF_USER.authority())
                .isNotEqualTo(CredentialKind.SESSION_TOKEN.authority());

        for (CredentialKind kind : CredentialKind.values()) {
            assertThat(CredentialKind.of(List.of(kind.asAuthority())))
                    .as("the authority for %s must read back as %s", kind, kind)
                    .isEqualTo(kind);
        }
    }

    @Test
    @DisplayName("NO credential is a null answer, not a guess")
    void noCredentialIsANullAnswerNotAGuess() {
        // An authentication with no credential authority was not built by any of the
        // platform's filters. The answer is null, because a guess here would put a false
        // actor in the audit trail.
        assertThat(CredentialKind.of((Authentication) null)).isNull();
        assertThat(CredentialKind.of(
                new UsernamePasswordAuthenticationToken("p", null, List.of())))
                .isNull();
        assertThat(CredentialKind.of(List.of(new SimpleGrantedAuthority("ROLE_ADMIN"))))
                .as("an unrelated authority must not be mistaken for a credential")
                .isNull();
    }

    @Test
    @DisplayName("the authority is namespaced so it cannot collide with a Spring role")
    void theAuthorityIsNamespaced() {
        for (CredentialKind kind : CredentialKind.values()) {
            assertThat(kind.authority())
                    .as("a role authority starts with ROLE_")
                    .doesNotStartWith("ROLE_");
            assertThat(kind.authority())
                    .as("a credential authority is namespaced")
                    .startsWith("CREDENTIAL_");
        }
    }
}
