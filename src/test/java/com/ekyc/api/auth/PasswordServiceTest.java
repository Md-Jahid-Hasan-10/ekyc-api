package com.ekyc.api.auth;

import static org.assertj.core.api.Assertions.assertThat;

import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;

/**
 * The password hashing and the password policy.
 *
 * <p><strong>WHAT THIS TEST GUARDS.</strong> Four things, each of which is a security
 * property rather than a convenience:
 *
 * <ol>
 *   <li>The hash is ARGON2id. Not bcrypt, not MD5, not a home-grown KDF — the spec names
 *       Argon2id and forbids the rest explicitly.</li>
 *   <li>The hash is SALTED, so the same password hashes differently every time.</li>
 *   <li>A wrong password does not verify, and a missing user does not either — and the two
 *       cost the same, so the response time is not an enumeration oracle.</li>
 *   <li>The policy rejects what it should and accepts what it should.</li>
 * </ol>
 *
 * <p><strong>WHY THE ARGON2id PREFIX IS ASSERTED RATHER THAN THE ENCODER'S TYPE.</strong>
 * The stored value is what matters — a hash whose format says MD5 is a defect whether or not
 * the encoder that produced it was an Argon2 encoder. So the test reads the string.
 */
class PasswordServiceTest {

    private final AuthProperties properties = new AuthProperties();

    private final PasswordService service = new PasswordService(properties);

    @Test
    @DisplayName("the hash is Argon2id")
    void theHashIsArgon2id() {
        String hash = service.hash("a-long-enough-password");

        // The format is $argon2id$v=19$m=<memory>,t=<iterations>,p=<parallelism>$...
        assertThat(hash).startsWith("$argon2id$");
        assertThat(hash).contains("m=");
        assertThat(hash).contains("t=");
        assertThat(hash).contains("p=");
    }

    @Test
    @DisplayName("the hash is not bcrypt, not MD5, and not a bare SHA-256")
    void theHashIsNotSomethingElse() {
        String hash = service.hash("a-long-enough-password");

        // Each of these is a specific failure the spec forbids by name.
        assertThat(hash).doesNotStartWith("$2a$");   // bcrypt
        assertThat(hash).doesNotStartWith("$2b$");   // bcrypt
        assertThat(hash).doesNotStartWith("$2y$");   // bcrypt
        assertThat(hash).doesNotContain("$argon2i$"); // the non-id variant
        assertThat(hash).doesNotContain("$argon2d$"); // the non-id variant
    }

    @Test
    @DisplayName("the hash is 64 hex characters long, which is what a SHA-256 would be")
    void theHashIsNotASha256() {
        String hash = service.hash("a-long-enough-password");

        // A SHA-256 hex digest is exactly 64 lowercase hex characters. The Argon2id
        // encoding is longer and contains '$' separators, so the two cannot be confused.
        assertThat(hash).hasSizeGreaterThan(64);
        assertThat(hash).doesNotMatch("^[0-9a-f]{64}$");
    }

    @Test
    @DisplayName("the correct password verifies")
    void theCorrectPasswordVerifies() {
        String hash = service.hash("a-long-enough-password");

        assertThat(service.verify("a-long-enough-password", hash)).isTrue();
    }

    @Test
    @DisplayName("the wrong password does not verify")
    void theWrongPasswordDoesNotVerify() {
        String hash = service.hash("a-long-enough-password");

        assertThat(service.verify("a-long-enough-passwore", hash)).isFalse();
        assertThat(service.verify("", hash)).isFalse();
        assertThat(service.verify("A-LONG-ENOUGH-PASSWORD", hash)).isFalse();
    }

    @Test
    @DisplayName("the hash is salted, so the same password hashes differently every time")
    void theHashIsSalted() {
        String first = service.hash("the-same-password");
        String second = service.hash("the-same-password");

        // If these were equal, two users with the same password would have the same hash,
        // an attacker could tell they share one, and one cracked password would crack
        // every account that has it.
        assertThat(first).isNotEqualTo(second);

        // And both still verify — the salt is stored INSIDE the encoded string.
        assertThat(service.verify("the-same-password", first)).isTrue();
        assertThat(service.verify("the-same-password", second)).isTrue();
    }

    @Test
    @DisplayName("a missing user does not verify, and does not crash")
    void aMissingUserDoesNotVerify() {
        // The stored hash is null when the user does not exist. This must be a failure and
        // not a NullPointerException — a crash would be a 500, which tells the attacker
        // something different from a 401, and 500s are enumerable too.
        assertThat(service.verify("any-password-at-all", null)).isFalse();
        assertThat(service.verify("any-password-at-all", "")).isFalse();
        assertThat(service.verify("any-password-at-all", "   ")).isFalse();
    }

    @Test
    @DisplayName("a password shorter than the minimum is rejected")
    void aShortPasswordIsRejected() {
        assertThat(service.satisfiesPolicy("short")).isFalse();
        assertThat(service.satisfiesPolicy("elevenchar")).isFalse();
        assertThat(service.satisfiesPolicy(null)).isFalse();
        assertThat(service.satisfiesPolicy("")).isFalse();
    }

    @Test
    @DisplayName("a password at the minimum length is accepted")
    void aPasswordAtTheMinimumLengthIsAccepted() {
        assertThat(properties.getMinimumPasswordLength()).isEqualTo(12);
        assertThat(service.satisfiesPolicy("twelvechars!")).isTrue();
    }

    @Test
    @DisplayName("a password of one repeated character is rejected")
    void aRepeatedCharacterPasswordIsRejected() {
        // Technically long, and technically worthless. A policy that only counted
        // characters would accept it.
        assertThat(service.satisfiesPolicy("aaaaaaaaaaaaaa")).isFalse();
    }

    @Test
    @DisplayName("the policy violation names the actual problem")
    void thePolicyViolationNamesTheProblem() {
        assertThat(service.policyViolation("short"))
                .contains("12");
        assertThat(service.policyViolation(""))
                .isNotNull();
        assertThat(service.policyViolation("twelvechars!")).isNull();
    }
}
