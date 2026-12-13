package com.ekyc.api.session.step;

import org.springframework.boot.context.properties.ConfigurationProperties;

/**
 * The two development bypasses — the identity card's and the selfie's.
 *
 * <p><strong>WHY THE BYPASS IS A SERVER FLAG AND NOT A CLIENT BUTTON.</strong> The web
 * app had a "no camera? continue without a photo" button, and the server had no idea it
 * existed: it stored whatever result it was handed and called the card VERIFIED. So the
 * button was a client-side claim about a verification that never happened, and nothing in
 * the platform's record said so.
 *
 * <p>Now the bypass is the SERVER's decision. The flag lives here, the flag defaults to
 * OFF, and the flag is what the step's own code consults before it accepts an unchecked
 * photograph. A client that lies about a verification is refused.
 *
 * <p><strong>AND WHY THE DEFAULT IS OFF.</strong> A flag that defaulted to ON would be a
 * flag that forgot to be switched off before a production deploy — and the failure would
 * be silent: every card in production would be accepted without being checked, and the
 * evidence would be the absence of a failure. The default is the SAFE answer.
 *
 * <p><strong>AND WHY THE PROFILE FILES ARE WHAT TURN IT ON.</strong> The local and dev
 * profiles set it to true, because a sandbox has no camera and no identity provider and
 * the journey must still be walkable. The sandbox and prod profiles do not set it, so it
 * stays false there.
 *
 * <p><strong>AND WHY THE PROPERTY NAMES ARE THE ONES THE SPEC NAMED.</strong>
 * {@code kyc.document.verification.bypass-enabled} and
 * {@code kyc.face.verification.bypass-enabled}. These names are in the specification and
 * in the deployment's environment, and a property whose name is changed on the way in is
 * a property whose default silently applies.
 */
@ConfigurationProperties(prefix = "kyc")
public class VerificationProperties {

    /**
     * The identity card's settings.
     */
    private final Document document = new Document();

    /**
     * The selfie's settings.
     */
    private final Face face = new Face();

    public Document getDocument() {
        return document;
    }

    public Face getFace() {
        return face;
    }

    /**
     * The identity card's settings.
     */
    public static class Document {

        /**
         * Whether the identity card check may be skipped.
         *
         * <p>When this is true the step accepts any photograph of either side, stores it,
         * and marks the result BYPASSED — never VERIFIED, because a card that was never
         * checked has not been verified.
         */
        private boolean bypassEnabled = false;

        public boolean isBypassEnabled() {
            return bypassEnabled;
        }

        public void setBypassEnabled(boolean bypassEnabled) {
            this.bypassEnabled = bypassEnabled;
        }
    }

    /**
     * The selfie's settings.
     */
    public static class Face {

        /**
         * Whether the face check may be skipped.
         *
         * <p>When this is true the step accepts any selfie, stores it, and marks the
         * result BYPASSED — never VERIFIED.
         */
        private boolean bypassEnabled = false;

        public boolean isBypassEnabled() {
            return bypassEnabled;
        }

        public void setBypassEnabled(boolean bypassEnabled) {
            this.bypassEnabled = bypassEnabled;
        }
    }
}
