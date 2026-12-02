package com.ekyc.api.session;

import com.ekyc.api.gateway.UnprocessableEntityException;
import java.util.Map;

/**
 * The session module's failures.
 *
 * <p><strong>THE HANDOFF-CODE FAILURES MUST NOT DISTINGUISH BETWEEN "WRONG", "EXPIRED"
 * AND "ALREADY USED".</strong>
 *
 * <p>They sound like different situations, and to the code they are — the service knows
 * which one happened. But to the CALLER they are the same situation: "this code does not
 * work". A caller who can tell an expired code from a used one from an unknown one has an
 * oracle: they can learn whether a code ever existed, and when it was spent, by trying
 * codes and watching the responses.
 *
 * <p>So all three produce the SAME status and the SAME message. The service logs which it
 * was; the caller is told one thing.
 */
public final class SessionExceptions {

    private SessionExceptions() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The base of the session module's failures.
     */
    public abstract static class SessionException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        protected SessionException(String message) {
            super(message);
        }
    }

    /**
     * The handoff code is not usable.
     *
     * <p><strong>ONE MESSAGE FOR ALL THREE REASONS — UNKNOWN, EXPIRED, ALREADY USED.</strong>
     * See the class javadoc. The distinction is in the log, never in the response.
     */
    public static class InvalidHandoffCode extends SessionException {

        private static final long serialVersionUID = 1L;

        /**
         * The single message every invalid code gets.
         *
         * <p>Deliberately says nothing about WHICH of the three things was wrong.
         */
        public static final String MESSAGE =
                "The handoff code is not valid. It may have expired, or it may already have been "
                        + "used. Start a new session, or resume the session you already have.";

        public InvalidHandoffCode() {
            super(MESSAGE);
        }
    }

    /**
     * The session is not in a state that permits the request.
     *
     * <p><strong>A COMPLETED, ABANDONED OR EXPIRED SESSION HAS NO LIVE TOKEN.</strong>
     * This is scenario #5: the session token must stop working the moment the session
     * completes, is abandoned or expires. It is not a delay — it is immediate.
     */
    public static class SessionNotActive extends SessionException {

        private static final long serialVersionUID = 1L;

        private final String status;

        public SessionNotActive(String status) {
            super("The session is " + status + ". Its token is no longer valid.");
            this.status = status;
        }

        /** The session's status. */
        public String status() {
            return status;
        }
    }

    /**
     * The tenant has no published configuration to pin the session to.
     *
     * <p><strong>A SESSION CANNOT EXIST WITHOUT A CONFIGURATION VERSION.</strong> The
     * session pins the configuration it will be verified under, and there has to be one to
     * pin. A tenant that has never published a configuration cannot start a journey, and
     * the error says so plainly rather than failing later with a null version.
     */
    public static class NoPublishedConfigVersion extends SessionException {

        private static final long serialVersionUID = 1L;

        public NoPublishedConfigVersion() {
            super("This tenant has no published configuration version. A session pins the "
                    + "configuration it is verified under, and there is none to pin. Publish a "
                    + "configuration version before starting a journey.");
        }
    }

    /**
     * The published configuration version has no modules.
     *
     * <p><strong>THIS IS A DIFFERENT FAILURE FROM "NO PUBLISHED CONFIG VERSION", AND THE
     * DISTINCTION IS THE WHOLE POINT OF HAVING TWO CLASSES.</strong>
     *
     * <p>A tenant with no published version has nothing to pin a session to — that is
     * {@link NoPublishedConfigVersion}. A tenant WITH a published version whose module set
     * is empty has published a journey with no steps, which cannot be started and cannot be
     * completed.
     *
     * <p><strong>THE TWO MUST NOT SHARE A MESSAGE, BECAUSE THEY NEED DIFFERENT FIXES.</strong>
     * "You have no published configuration version" sends the bank to the publish button.
     * "Your published configuration version has no steps in it" sends them to the
     * configuration editor, to add the steps. One message for both would send half the
     * callers to the wrong screen and leave them there.
     *
     * <p>The publish-time validation refuses an empty module set already — PHONE_OTP is
     * mandatory — so this is a second line of defence against a version that reached the
     * database by some other route.
     */
    public static class PublishedConfigHasNoModules extends SessionException {

        private static final long serialVersionUID = 1L;

        public PublishedConfigHasNoModules() {
            super("The published configuration version has no steps in it. A journey needs at "
                    + "least the phone step, and a session cannot start without one. Add the "
                    + "steps to the configuration and publish it again.");
        }
    }

    /**
     * A request that breaks a rule the platform enforces.
     *
     * <p>A thin wrapper over the gateway's own {@link UnprocessableEntityException}, so the
     * session module's failures travel through the same envelope as every other failure in
     * the system — one shape, one code path.
     */
    public static class Unprocessable extends UnprocessableEntityException {

        private static final long serialVersionUID = 1L;

        public Unprocessable(String code, String message, Map<String, Object> details) {
            super(code, message, details);
        }
    }
}
