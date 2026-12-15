package com.ekyc.api.session;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the session module's configuration properties.
 *
 * <p><strong>WHY THE PROPERTIES ARE REGISTERED HERE AND NOT ON THE APPLICATION CLASS.</strong>
 * Each module owns its own properties, and the module's own configuration class is where
 * they are enabled. The alternative — one central class enabling every module's properties
 * — means every module's configuration is loaded even when that module is not used, and
 * the list of enabled properties grows in a file that has nothing to do with any of them.
 *
 * <p>The application class enables only the properties that belong to no single module —
 * the gateway's, the JWT's and the auth module's are enabled by their own modules' classes
 * for the same reason.
 */
@Configuration
@EnableConfigurationProperties({SessionProperties.class, EncryptionProperties.class,
        com.ekyc.api.session.otp.OtpProperties.class,
        com.ekyc.api.session.resume.ResumeProperties.class,
        com.ekyc.api.session.duplicate.KycDuplicateProperties.class,
        com.ekyc.api.session.idempotency.IdempotencyProperties.class})
public class SessionConfiguration {
}
