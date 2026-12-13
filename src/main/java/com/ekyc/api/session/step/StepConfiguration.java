package com.ekyc.api.session.step;

import org.springframework.boot.context.properties.EnableConfigurationProperties;
import org.springframework.context.annotation.Configuration;

/**
 * Registers the step module's configuration properties.
 *
 * <p><strong>WHY THE STEP MODULE OWNS THE BYPASS FLAGS.</strong> The flags decide whether
 * a photograph is checked or accepted as-is, and that decision belongs to the step — the
 * same reason the registry owns the dependency graph and the payload validator owns the
 * field rules. So the flags are enabled here, next to the code that reads them, rather
 * than in a central list of every module's properties.
 */
@Configuration
@EnableConfigurationProperties(VerificationProperties.class)
public class StepConfiguration {
}
