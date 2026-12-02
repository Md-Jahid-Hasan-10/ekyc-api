package com.ekyc.api.gateway;

import java.util.Map;
import java.util.Objects;

/**
 * The request was well-formed but breaks a rule the platform enforces.
 *
 * <p><strong>422, NOT 400.</strong> The distinction matters to the bank's integration:
 * a 400 means "you sent me something malformed — fix your request", and a 422 means "your
 * request is fine, but the thing you are asking for is not allowed in the current state".
 * A step submitted out of order is a 422. A missing required field is a 400.
 *
 * <p>Collapsing the two would leave the bank unable to tell the caller whether to retry
 * the same request or to change it.
 *
 * <p>The {@link #getCode() code} is a stable machine-readable string, like
 * {@code "workflow.step_out_of_order"}. The bank branches on it.
 */
public class UnprocessableEntityException extends RuntimeException {

    private final String code;

    private final Map<String, Object> details;

    /**
     * An unprocessable request with no extra detail.
     *
     * @param code    stable machine-readable identifier
     * @param message human-readable description
     */
    public UnprocessableEntityException(String code, String message) {
        this(code, message, Map.of());
    }

    /**
     * An unprocessable request with structured detail.
     *
     * @param code    stable machine-readable identifier
     * @param message human-readable description
     * @param details structured specifics — the offending step, the conflicting value
     */
    public UnprocessableEntityException(String code, String message, Map<String, Object> details) {
        super(message);
        this.code = Objects.requireNonNull(code, "code is required — the bank branches on it");
        this.details = details == null ? Map.of() : Map.copyOf(details);
    }

    /** The stable machine-readable identifier for this failure. */
    public String getCode() {
        return code;
    }

    /** The structured specifics for this failure. Never null. */
    public Map<String, Object> getDetails() {
        return details;
    }
}
