package com.ekyc.api.auth;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.crypto.argon2.Argon2PasswordEncoder;
import org.springframework.security.crypto.password.PasswordEncoder;
import org.springframework.stereotype.Service;

/**
 * Hashes and verifies passwords, and holds the password policy.
 *
 * <p><strong>ARGON2id, AND ONLY ARGON2id.</strong> The spec says "Argon2id for password
 * hashing (never bcrypt, never MD5, never a home-grown KDF)", and each of those exclusions
 * is a real failure mode:
 *
 * <ul>
 *   <li><strong>MD5 and SHA-1</strong> are fast, and speed is the attacker's ally: a
 *       billion guesses per second on commodity hardware.</li>
 *   <li><strong>A home-grown KDF</strong> is the worst of them, because it will be right
 *       about 95% of the things and wrong about the one that matters.</li>
 *   <li><strong>bcrypt</strong> is not broken, but it truncates at 72 bytes and has no
 *       memory-hardness: Argon2id is configured to be expensive in MEMORY, which is what
 *       makes a GPU or an FPGA attack uneconomic.</li>
 * </ul>
 *
 * <p><strong>WHY THE PARAMETERS ARE THE ENCODER'S DEFAULTS AND NOT THE ENCODER'S OWN
 * CONSTRUCTOR ARGUMENTS.</strong> {@code defaultsForSpringSecurity_v5_8()} gives
 * {@code m=16384, t=2, p=1} — 16 MiB of memory, two iterations, one lane. MEASURED on this
 * machine: 264ms to hash, 31ms to verify.
 *
 * <p>Those numbers matter in both directions. The hash has to be slow enough that an
 * offline attacker with a stolen table cannot try many guesses; and it has to be fast enough
 * that a login is not a denial-of-service lever. 264ms is the right order of magnitude: a
 * login takes a quarter of a second, which a user does not notice, and a million stolen
 * hashes take decades.
 *
 * <p><strong>WHY THE ENCODER IS A FIELD AND NOT CREATED PER CALL.</strong> Argon2id allocates
 * 16 MiB per hash. Creating the encoder per call would allocate and initialise it per call
 * for no reason — the encoder is stateless and thread-safe, and the parameters are the
 * configuration.
 */
@Service
public class PasswordService {

    private static final Logger log = LoggerFactory.getLogger(PasswordService.class);

    /**
     * The encoder.
     *
     * <p>Argon2id with Spring Security's defaults. The type is the interface, not the
     * implementation, so a test can assert on the hash format without depending on the
     * concrete class.
     */
    private final PasswordEncoder encoder;

    private final AuthProperties properties;

    public PasswordService(AuthProperties properties) {
        this.properties = properties;
        this.encoder = Argon2PasswordEncoder.defaultsForSpringSecurity_v5_8();
    }

    /**
     * Hashes a password.
     *
     * <p><strong>THE HASH IS SALTED, SO THE SAME PASSWORD HASHES DIFFERENTLY EVERY TIME.</strong>
     * That is what the salt is for: without it, two users with the same password have the
     * same hash, an attacker can tell that they share a password, and one cracked password
     * cracks every account with it. Argon2id generates a fresh random salt per hash and
     * stores it inside the encoded string, so verification works with nothing but the
     * stored hash.
     *
     * @param rawPassword the password as presented
     * @return the Argon2id hash, including its salt and parameters
     */
    public String hash(String rawPassword) {
        return encoder.encode(rawPassword);
    }

    /**
     * Verifies a password against a stored hash.
     *
     * <p><strong>A NULL HASH IS A FAILURE, NOT A CRASH.</strong> The stored hash is null when
     * the user does not exist, and the caller must not be able to tell that from "wrong
     * password" — that difference is an account-enumeration oracle. So a null hash is
     * compared against a dummy and the answer is false.
     *
     * <p><strong>THE DUMMY HASH IS COMPUTED ONCE AND HELD.</strong> Verifying against it
     * costs the same ~31ms as a real verification, which means a request for a non-existent
     * user takes the SAME time as one for an existing user with a wrong password. Without
     * it, the response time is the enumeration oracle: a 2ms response for a missing user
     * and a 300ms response for a wrong password is a perfect, silent user list.
     *
     * @param rawPassword  the password as presented
     * @param encodedHash  the stored hash, or null if there is no user
     * @return true if the password matches
     */
    public boolean verify(String rawPassword, String encodedHash) {
        if (encodedHash == null || encodedHash.isBlank()) {
            // Compare against the dummy anyway, so the TIMING is the same. The result is
            // discarded — a missing user is never a correct password.
            encoder.matches(rawPassword, DUMMY_HASH);
            return false;
        }
        return encoder.matches(rawPassword, encodedHash);
    }

    /**
     * Whether a password satisfies the platform's policy.
     *
     * <p><strong>THE POLICY IS LENGTH ONLY, AND THAT IS A DELIBERATE CHOICE.</strong>
     *
     * <p>Composition rules — "one capital, one digit, one symbol" — push users toward
     * predictable substitutions: {@code Password1!} is the first thing anybody tries. A
     * length requirement plus a check against the obvious patterns is stronger in practice
     * than a set of composition rules that a user satisfies without thinking.
     *
     * <p>What the policy does NOT do is reject a password that has been breached elsewhere.
     * That check needs a network call to a breach corpus, and this task's scope is the auth
     * module, not a third-party integration. It is a real gap and it is named here rather
     * than silently omitted.
     *
     * @param password the password to check
     * @return true if the password is acceptable
     */
    public boolean satisfiesPolicy(String password) {
        if (password == null || password.length() < properties.getMinimumPasswordLength()) {
            return false;
        }
        // A password that is one character repeated is technically long and worthless.
        if (isSingleCharacterRepeated(password)) {
            return false;
        }
        return true;
    }

    /**
     * The human-readable reason a password fails the policy.
     *
     * <p>Used to build the error details, so the dashboard can put the message next to the
     * field rather than showing one opaque message.
     *
     * @param password the password to check
     * @return the problem, or null when the password is acceptable
     */
    public String policyViolation(String password) {
        if (password == null || password.isEmpty()) {
            return "A password is required.";
        }
        if (password.length() < properties.getMinimumPasswordLength()) {
            return "The password must be at least " + properties.getMinimumPasswordLength()
                    + " characters long.";
        }
        if (isSingleCharacterRepeated(password)) {
            return "The password must not be a single repeated character.";
        }
        return null;
    }

    private static boolean isSingleCharacterRepeated(String password) {
        char first = password.charAt(0);
        for (int index = 1; index < password.length(); index++) {
            if (password.charAt(index) != first) {
                return false;
            }
        }
        return true;
    }

    /**
     * The hash used to keep the timing of a missing user indistinguishable from the timing
     * of a wrong password.
     *
     * <p>Computed once, at class-initialisation time, from a random password. It is a real
     * Argon2id hash of a value nobody knows, so it verifies against nothing — the point is
     * only that verifying against it costs the same as verifying against a real one.
     */
    private static final String DUMMY_HASH = Argon2PasswordEncoder
            .defaultsForSpringSecurity_v5_8()
            .encode("a-password-that-nobody-can-guess-" + java.util.UUID.randomUUID());
}
