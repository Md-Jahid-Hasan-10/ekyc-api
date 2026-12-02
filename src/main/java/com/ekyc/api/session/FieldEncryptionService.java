package com.ekyc.api.session;

import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.security.GeneralSecurityException;
import java.security.SecureRandom;
import java.util.Base64;
import javax.crypto.Cipher;
import javax.crypto.SecretKey;
import javax.crypto.spec.GCMParameterSpec;
import javax.crypto.spec.SecretKeySpec;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.stereotype.Service;

/**
 * Encrypts and decrypts a customer's contact details at rest.
 *
 * <p><strong>WHY THE CUSTOMER'S EMAIL IS ENCRYPTED AND NOT JUST HASHED.</strong> The
 * session table stores the email three ways, and the three do different jobs:
 *
 * <ul>
 *   <li>{@code customer_email_ciphertext} — the value, encrypted. The platform must be able
 *       to READ the address, because it has to send the customer an email during the
 *       {@code EMAIL_OTP} step. A hash cannot be read.</li>
 *   <li>{@code customer_email_hash} — for LOOKUP. "Has this customer already been verified
 *       under this email?" is a question a hash answers and a ciphertext does not.</li>
 *   <li>{@code customer_email_masked} — for DISPLAY. {@code a***@example.com} can be shown
 *       to a reviewer without disclosing the address, and a masked value in a support
 *       ticket discloses nothing.</li>
 * </ul>
 *
 * <p>So the value is encrypted rather than hashed, and the hash is a separate lookup
 * column rather than something derived from the ciphertext.
 *
 * <p><strong>WHY AES-256-GCM AND NOT AES-CBC.</strong> GCM is authenticated: it carries a
 * tag that proves the ciphertext was not altered. CBC has no such tag, so a modified
 * ciphertext decrypts to garbage — and the platform cannot tell the difference between
 * "corrupted" and "tampered with". For a value that will eventually be emailed to a
 * customer, "somebody edited this in the database" is not an acceptable failure mode.
 *
 * <p><strong>WHY A FRESH IV FOR EVERY VALUE.</strong> GCM's security depends on never
 * reusing an IV with the same key. Encrypting two equal values with the same IV produces
 * the same ciphertext, which leaks that the two values are equal — a classic confirmation
 * oracle. The IV is therefore random per call and stored alongside the ciphertext.
 *
 * <p><strong>THE STORED FORMAT.</strong>
 *
 * <pre>
 *   bytes 0..11   the 12-byte IV
 *   bytes 12..15  the 4-byte GCM tag, big-endian
 *   bytes 16..    the ciphertext
 * </pre>
 *
 * <p>The IV and tag are not secrets — the tag is a MAC, not a key — so they live in the
 * same {@code bytea} column as the ciphertext. One column, one write, no chance of the IV
 * being separated from the value it belongs to.
 */
@Service
public class FieldEncryptionService {

    private static final Logger log = LoggerFactory.getLogger(FieldEncryptionService.class);

    /**
     * The transformation: AES in Galois/Counter Mode.
     */
    private static final String TRANSFORMATION = "AES/GCM/NoPadding";

    /**
     * The key algorithm.
     */
    private static final String ALGORITHM = "AES";

    /**
     * The GCM tag length in bits. 128 bits is the standard tag length.
     */
    private static final int TAG_LENGTH_BITS = 128;

    /**
     * The GCM IV length in bytes. 96 bits is the length GCM is defined for, and it is the
     * length the JCE's GCM implementation is optimised for. A non-96-bit IV is legal GCM
     * but is derived by hashing, which costs an extra SHA-256 per operation.
     */
    private static final int IV_LENGTH_BYTES = 12;

    /**
     * The master key.
     */
    private final SecretKey masterKey;

    private final SecureRandom random = new SecureRandom();

    /**
     * Decodes and validates the master key.
     *
     * <p><strong>THE KEY LENGTH IS CHECKED HERE, NOT DEFERRED TO THE JCE.</strong> An
     * AES key of the wrong length produces "Invalid AES key length: 17" from deep inside
     * the cipher, which names a symptom and not the cause. Worse, some providers silently
     * accept a shorter key by using it as-is — which would mean the platform believed it
     * was using AES-256 while using AES-128, and every value already encrypted under it
     * would be unreadable if the key were later corrected.
     *
     * @param properties the encryption configuration
     */
    public FieldEncryptionService(EncryptionProperties properties) {
        this.masterKey = decodeKey(properties.getMasterKey());
    }

    /**
     * Encrypts a value.
     *
     * @param plaintext the value to encrypt
     * @return the IV, the tag and the ciphertext, concatenated
     */
    public byte[] encrypt(String plaintext) {
        if (plaintext == null) {
            throw new IllegalArgumentException("plaintext must not be null.");
        }
        try {
            byte[] iv = new byte[IV_LENGTH_BYTES];
            random.nextBytes(iv);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.ENCRYPT_MODE, masterKey, new GCMParameterSpec(TAG_LENGTH_BITS, iv));

            byte[] ciphertext = cipher.doFinal(plaintext.getBytes(StandardCharsets.UTF_8));

            ByteBuffer buffer = ByteBuffer.allocate(IV_LENGTH_BYTES + 4 + ciphertext.length);
            buffer.put(iv);
            buffer.putInt(ciphertext.length);
            buffer.put(ciphertext);
            return buffer.array();
        } catch (GeneralSecurityException exception) {
            throw new IllegalStateException("Encryption failed. The master key is configured and "
                    + "the plaintext is not the problem — this is a platform fault.", exception);
        }
    }

    /**
     * Decrypts a value produced by {@link #encrypt(String)}.
     *
     * @param stored the IV, the length and the ciphertext
     * @return the plaintext
     * @throws IllegalArgumentException if the stored bytes are not in the expected shape, or
     *                                  if the authentication tag does not verify
     */
    public String decrypt(byte[] stored) {
        if (stored == null || stored.length < IV_LENGTH_BYTES + 4) {
            throw new IllegalArgumentException(
                    "The stored ciphertext is not in the expected shape.");
        }
        try {
            ByteBuffer buffer = ByteBuffer.wrap(stored);
            byte[] iv = new byte[IV_LENGTH_BYTES];
            buffer.get(iv);
            int ciphertextLength = buffer.getInt();
            if (ciphertextLength < 0 || ciphertextLength > buffer.remaining()) {
                throw new IllegalArgumentException(
                        "The stored ciphertext is not in the expected shape.");
            }
            byte[] ciphertext = new byte[ciphertextLength];
            buffer.get(ciphertext);

            Cipher cipher = Cipher.getInstance(TRANSFORMATION);
            cipher.init(Cipher.DECRYPT_MODE, masterKey, new GCMParameterSpec(TAG_LENGTH_BITS, iv));
            return new String(cipher.doFinal(ciphertext), StandardCharsets.UTF_8);
        } catch (GeneralSecurityException exception) {
            // A GCM tag mismatch lands here. That means the ciphertext was altered, or the
            // key is different from the one that encrypted it. Both are worth a loud
            // failure — silently returning garbage would send garbage to a customer.
            log.error("Decryption failed — the authentication tag did not verify. The stored "
                    + "value was altered, or the master key has changed.");
            throw new IllegalStateException(
                    "Decryption failed: the authentication tag did not verify. The stored value "
                            + "was altered, or the master key has changed.", exception);
        }
    }

    /**
     * The SHA-256 hash of a value, hex-encoded.
     *
     * <p><strong>THE SAME ENCODING AS THE API KEY HASH AND THE SESSION TOKEN HASH.</strong>
     * One hashing mechanism, one implementation, one thing to audit.
     *
     * @param value the value to hash
     * @return the lowercase hex SHA-256
     */
    public static String hash(String value) {
        try {
            java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
            byte[] hash = digest.digest(value.getBytes(StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(hash);
        } catch (java.security.NoSuchAlgorithmException exception) {
            throw new IllegalStateException(
                    "SHA-256 is not available in this JVM. Every Java platform must provide it.",
                    exception);
        }
    }

    /**
     * Masks an email for display.
     *
     * <p><strong>THE LOCAL PART IS KEPT SHORT BY DESIGN.</strong> {@code a***@example.com}
     * shows the customer to a human without disclosing the address. The domain is kept
     * whole because it is the part that identifies the provider, and it is not what
     * distinguishes one customer from another.
     *
     * @param email the address to mask
     * @return the masked form, or a generic placeholder if the address cannot be parsed
     */
    public static String maskEmail(String email) {
        if (email == null || email.isBlank()) {
            return null;
        }
        int at = email.indexOf('@');
        if (at <= 0 || at == email.length() - 1) {
            return "***";
        }
        String local = email.substring(0, at);
        String domain = email.substring(at);
        String head = local.substring(0, 1);
        return head + "***" + domain;
    }

    /**
     * Decodes and validates the master key.
     */
    private SecretKey decodeKey(String encoded) {
        if (encoded == null || encoded.isBlank()) {
            throw new IllegalStateException(
                    "No encryption master key is configured. Set EKYC_ENCRYPTION_MASTER_KEY to a "
                            + "Base64-encoded 32-byte value. The prod profile's startup "
                            + "validator fails the boot naming the missing variable.");
        }
        byte[] keyBytes;
        try {
            keyBytes = Base64.getDecoder().decode(encoded.trim());
        } catch (IllegalArgumentException exception) {
            throw new IllegalStateException(
                    "The encryption master key is not valid Base64. It must be a Base64-encoded "
                            + "32-byte value — generate one with "
                            + "`openssl rand -base64 32`.", exception);
        }
        if (keyBytes.length != EncryptionProperties.KEY_LENGTH_BYTES) {
            throw new IllegalStateException(
                    "The encryption master key decodes to " + keyBytes.length + " bytes, but "
                            + "AES-256 needs exactly " + EncryptionProperties.KEY_LENGTH_BYTES
                            + ". Generate one with `openssl rand -base64 32`.");
        }
        return new SecretKeySpec(keyBytes, ALGORITHM);
    }
}
