package com.ekyc.api.gateway;

import java.util.Map;
import java.util.Objects;

/**
 * The request was well-formed, and something already exists that it would create.
 *
 * <p><strong>409, AND NOT A 422.</strong> The distinction is the same one the review module
 * draws with its stale-write refusal: a 422 says "your request is fine, but the state does
 * not allow it" — and the remedy is to CHANGE the request. A 409 says "somebody else got
 * there first" — and the remedy is to RELOAD and try again, or to use a different value.
 *
 * <p>Creating a staff member whose email is already taken is a 409 and not a 422, because
 * the bank cannot change the request into a valid one by sending it again: the email has to
 * be a different email, and only the person typing it knows which one that is.
 *
 * <p>The {@link #getCode() code} is a stable machine-readable string. The bank branches on
 * it, and so does the form, which puts the message next to the field that caused it.
 */
public class ConflictException extends RuntimeException {

    private final String code;

    private final Map<String, Object> details;

    /**
     * A conflict with no extra detail.
     *
     * @param code    stable machine-readable identifier
     * @param message human-readable description
     */
    public ConflictException(String code, String message) {
        this(code, message, Map.of());
    }

    /**
     * A conflict with structured detail.
     *
     * @param code    stable machine-readable identifier
     * @param message human-readable description
     * @param details structured specifics — the field that conflicted, the existing value
     */
    public ConflictException(String code, String message, Map<String, Object> details) {
        super(message);
        this.code = Objects.requireNonNull(code, "code is required — the caller branches on it");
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
