package com.ekyc.api.client;

import com.ekyc.api.gateway.UnprocessableEntityException;
import java.util.List;
import java.util.Map;

/**
 * The client module's failures.
 *
 * <p><strong>WHY THESE MAP TO 422 AND NOT 400.</strong> A 400 means "you sent me something
 * malformed"; a 422 means "your request is fine, but the thing you are asking for is not
 * allowed in the current state". Every failure in this class is the second kind: a
 * well-formed request that breaks a rule the platform enforces.
 *
 * <ul>
 *   <li>A write that would disable a policy floor → 422. The request is well-formed and the
 *       caller is authenticated; the VALUE is not allowed.</li>
 *   <li>An attempt to edit a published config version → 422. It was published, so it is
 *       immutable, and no retry will help.</li>
 *   <li>An invalid config payload → 422, with the offending step and the rule it broke, so
 *       the client can fix the config from the message alone.</li>
 * </ul>
 *
 * <p><strong>WHY A FLOOR VIOLATION IS REJECTED AND NOT SILENTLY IGNORED.</strong> The
 * alternative — accepting the write and keeping the floor — would leave the caller
 * believing the change had been applied. The caller would then believe, for example, that
 * consent was no longer required, and would build a flow on that belief. A silent no-op on a
 * compliance control is worse than a refusal, because the refusal is visible and the no-op
 * is not.
 */
public final class ClientExceptions {

    private ClientExceptions() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The base of the client module's failures.
     */
    public abstract static class ClientException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        protected ClientException(String message) {
            super(message);
        }
    }

    /**
     * A write that would disable a policy floor.
     *
     * <p><strong>THE FLOORS ARE NOT CONFIGURABLE.</strong> {@code consent_required},
     * {@code phone_otp_required} and {@code four_eyes_required} may not be disabled, and the
     * retention periods may not go below the floor. The write is REJECTED — not silently
     * ignored.
     */
    public static class PolicyFloorViolation extends ClientException {

        private static final long serialVersionUID = 1L;

        private final String field;

        private final String violation;

        public PolicyFloorViolation(String field, String violation) {
            super("The write would disable a policy floor: " + field + " — " + violation);
            this.field = field;
            this.violation = violation;
        }

        /** The field that would have broken the floor. */
        public String field() {
            return field;
        }

        /** The specific rule that was broken. */
        public String violation() {
            return violation;
        }
    }

    /**
     * An attempt to change something that may not be changed.
     *
     * <p>A published config version is immutable — editing it is rejected, and publishing it
     * again is rejected. The tenant publishes a NEW version instead.
     */
    public static class ImmutableResource extends ClientException {

        private static final long serialVersionUID = 1L;

        public ImmutableResource(String message) {
            super(message);
        }
    }

    /**
     * The config payload is not valid.
     *
     * <p><strong>EVERY VIOLATION IS RETURNED, NOT JUST THE FIRST.</strong> The task says the
     * client must be able to fix the config from the message alone, and a client fixing one
     * problem per round trip on a config with four problems is a client that gives up. So
     * the whole list comes back at once, each naming the offending step and the rule it
     * broke.
     */
    public static class InvalidConfigPayload extends ClientException {

        private static final long serialVersionUID = 1L;

        private final List<String> violations;

        public InvalidConfigPayload(List<String> violations) {
            super("The configuration payload is not valid: " + String.join("; ", violations));
            this.violations = List.copyOf(violations);
        }

        /** Every violation found, in a stable order. */
        public List<String> violations() {
            return violations;
        }
    }

    /**
     * The resource does not exist, or is not this tenant's.
     *
     * <p><strong>ONE MESSAGE FOR BOTH, AND THE REASON IS THE SAME ONE THE AUTH MODULE USES.</strong>
     * "No such key" and "that key belongs to another tenant" must not be distinguishable,
     * because the second is an existence oracle across tenants. The RLS policy would return
     * no rows for a cross-tenant read anyway — the database already fails closed — so the
     * message is chosen to match what the database did.
     */
    public static class NotFound extends ClientException {

        private static final long serialVersionUID = 1L;

        public NotFound(String message) {
            super(message);
        }
    }

    /**
     * The request breaks a rule the platform enforces.
     *
     * <p>A thin wrapper over the gateway's own {@link UnprocessableEntityException}, so the
     * client module's failures travel through the same envelope as every other failure in
     * the system — one shape, one code path.
     */
    public static class Unprocessable extends UnprocessableEntityException {

        private static final long serialVersionUID = 1L;

        public Unprocessable(String code, String message, Map<String, Object> details) {
            super(code, message, details);
        }
    }
}
