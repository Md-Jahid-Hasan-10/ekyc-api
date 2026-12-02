package com.ekyc.api.common;

/**
 * The secrets the integration tests need, in one place.
 *
 * <p><strong>WHY THIS EXISTS.</strong> Five ITs boot the full Spring context, and each one
 * has to supply the credentials the context refuses to start without. Before task 8.1
 * that was one secret — the JWT signing key — and {@code AuthIT} was the only IT that
 * needed it, because the JWT filters fail closed on a missing key rather than refusing
 * to boot.
 *
 * <p>Task 8.1's encryption key is different: {@link com.ekyc.api.session.FieldEncryptionService}
 * decodes the master key in its constructor, so a missing key refuses the BOOT. That is
 * the correct behaviour for production — a platform that cannot decrypt its own stored
 * values must not start — but it means every context-booting IT now needs the key.
 *
 * <p>So the key lives here, defined once, and every IT registers it. The alternative —
 * five copies of the same Base64 literal — is the kind of duplication that rots: one IT
 * gets a different key, and the failure is a ciphertext that will not decrypt, which
 * looks like corruption rather than a typo.
 *
 * <p><strong>THE KEY IS NOT A SECRET.</strong> It is a fixed, published, test-only value
 * that encrypts nothing that matters. It is checked into the repository on purpose: a
 * test key that had to be supplied from outside would make the test suite depend on the
 * developer's shell.
 *
 * <p><strong>THIS IS NOT THE PRODUCTION KEY.</strong> The sandbox and prod profiles both
 * take {@code EKYC_ENCRYPTION_MASTER_KEY} from the environment with no default, and the
 * prod profile's startup validator fails the boot naming the missing variable. A checked-in
 * default in {@code application.yml} would be a checked-in secret, and it is deliberately
 * absent.
 */
public final class IntegrationTestSecrets {

    /**
     * A JWT signing secret. 32 bytes minimum for HS256, and not a real one.
     */
    public static final String JWT_SECRET =
            "an-integration-test-signing-secret-of-adequate-length";

    /**
     * A Base64-encoded 32-byte AES-256 key. Not a real one.
     *
     * <p>Decodes to 32 bytes, which is what AES-256 requires, so the key length check in
     * {@code FieldEncryptionService} passes and the IT exercises the real cipher.
     */
    public static final String ENCRYPTION_MASTER_KEY =
            "AAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAA=";

    private IntegrationTestSecrets() {
        throw new AssertionError("This class is not instantiable.");
    }
}
