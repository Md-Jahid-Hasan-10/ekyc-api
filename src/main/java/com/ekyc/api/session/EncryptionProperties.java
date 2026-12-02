package com.ekyc.api.session;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The encryption configuration.
 *
 * <p><strong>THE MASTER KEY IS READ FROM THE ENVIRONMENT AND NEVER FROM A FILE.</strong>
 * The {@code prod} profile uses a bare {@code ${EKYC_ENCRYPTION_MASTER_KEY}} with no
 * default, and the startup validator from task 4.1 fails the boot naming the missing
 * variable. A key in a checked-in file is a published key.
 *
 * <p><strong>THE KEY IS BASE64, AND IT DECODES TO EXACTLY 32 BYTES.</strong> AES-256 needs
 * a 256-bit key. The property is decoded and then CHECKED, rather than trusted: a key of
 * the wrong length either throws inside the JCE with an opaque message
 * ("Invalid AES key length: 17") or — worse, on some providers — is silently padded or
 * truncated to a different key, and every value the platform has ever encrypted with it
 * becomes unreadable.
 */
@ConfigurationProperties(prefix = "ekyc.encryption")
public class EncryptionProperties {

    /**
     * The number of bytes in an AES-256 key.
     */
    public static final int KEY_LENGTH_BYTES = 32;

    /**
     * The master key, Base64-encoded.
     */
    private String masterKey;

    public String getMasterKey() {
        return masterKey;
    }

    public void setMasterKey(String masterKey) {
        this.masterKey = masterKey;
    }
}
