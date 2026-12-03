package com.ekyc.api.session.idempotency;

import java.util.Map;

/**
 * The idempotency module's failures.
 *
 * <p><strong>THE 409 IS THE ONLY FAILURE THIS MODULE HAS, AND IT IS A CLIENT ERROR.</strong>
 *
 * <p>A repeated key with a DIFFERENT body is not a platform fault and not a transient
 * error: the bank has reused a key for a different request. Silently returning the
 * original session would be worse than the failure, because the bank would believe the
 * second request had created a session when in fact the first one's session was returned
 * to it — and the second request's customer would never be verified.
 *
 * <p>So it is a 409 CONFLICT, and the message says what to do: use a new key.
 */
public final class IdempotencyExceptions {

    private IdempotencyExceptions() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The code for a key that was reused for a different request.
     */
    public static final String KEY_REUSED = "session.idempotency_key_reused";

    /**
     * The code for a key the platform will not accept.
     */
    public static final String KEY_INVALID = "session.idempotency_key_invalid";

    /**
     * A key that was reused for a different request.
     */
    public static class KeyReused extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public KeyReused(String key) {
            super("This Idempotency-Key has already been used for a different request. "
                    + "Each request needs its own key. The key that was used here was \""
                    + key + "\".");
        }
    }

    /**
     * A key the platform will not accept — empty, or too long.
     */
    public static class InvalidKey extends RuntimeException {

        private static final long serialVersionUID = 1L;

        public InvalidKey(String message, Map<String, Object> details) {
            super(message);
            this.details = details;
        }

        private final Map<String, Object> details;

        /**
         * The details the refusal carries.
         */
        public Map<String, Object> details() {
            return details;
        }
    }
}
