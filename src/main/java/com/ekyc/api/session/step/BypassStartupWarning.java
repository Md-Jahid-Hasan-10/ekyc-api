package com.ekyc.api.session.step;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.core.env.Environment;
import org.springframework.stereotype.Component;

/**
 * Warns, ONCE, at startup, that a photographic bypass is switched on.
 *
 * <p><strong>WHY A WARNING AND NOT A REFUSAL.</strong> The bypass exists so a developer
 * with no webcam can walk the nine-step journey to its end, and it is ON in the sandbox
 * for exactly that reason. Refusing to start would make the sandbox useless. But the
 * bypass is the one switch in this platform whose failure is SILENT: a case accepted
 * without a check looks exactly like a case that was checked, except for the word
 * BYPASSED in a result column nobody reads on a busy morning.
 *
 * <p>So the startup log says so, loudly, in the log every operator reads first.
 *
 * <p><strong>AND WHY IT IS ONE LINE, NOT ONE LINE PER STEP.</strong> The specification
 * asks for "one warning at startup". Two warnings — one per bypass — would be two lines
 * describing one situation, and an operator scanning the log would read them as two
 * problems rather than one.
 *
 * <p><strong>AND WHY IT SAYS WHICH ONES ARE ON.</strong> "A bypass is on" is a warning
 * somebody has to go and investigate. "The identity card bypass and the face bypass are
 * on" is a warning somebody can act on in one step, by turning them off.
 *
 * <p><strong>AND WHY IT NEVER NAMES A CUSTOMER.</strong> Nothing here touches a session,
 * a photograph or a result — it reads two booleans and writes a line. No personal data
 * reaches the log.
 */
@Component
public class BypassStartupWarning {

    private static final Logger log = LoggerFactory.getLogger(BypassStartupWarning.class);

    private final VerificationProperties properties;
    private final Environment environment;

    public BypassStartupWarning(VerificationProperties properties, Environment environment) {
        this.properties = properties;
        this.environment = environment;
    }

    /**
     * Writes the warning, if there is anything to warn about.
     *
     * @param event the ready event
     */
    @EventListener(ApplicationReadyEvent.class)
    public void onApplicationReady(ApplicationReadyEvent event) {
        boolean documentBypass = properties.getDocument().isBypassEnabled();
        boolean faceBypass = properties.getFace().isBypassEnabled();

        if (!documentBypass && !faceBypass) {
            return;
        }

        StringBuilder which = new StringBuilder();
        if (documentBypass) {
            which.append("kyc.document.verification.bypass-enabled");
        }
        if (faceBypass) {
            if (which.length() > 0) {
                which.append(" and ");
            }
            which.append("kyc.face.verification.bypass-enabled");
        }

        log.warn("WARNING: the photographic bypass is ON ({}). Identity card photographs and "
                        + "selfies are accepted WITHOUT any check. The images are still stored and "
                        + "the recorded result says BYPASSED, but no authenticity or face "
                        + "comparison is performed. Active profile: {}.",
                which, profileName());
    }

    /**
     * The name of the active profile, for the warning line.
     *
     * @return the active profile names, or "default"
     */
    private String profileName() {
        String[] profiles = environment.getActiveProfiles();
        if (profiles == null || profiles.length == 0) {
            return "default";
        }
        return String.join(",", profiles);
    }
}
