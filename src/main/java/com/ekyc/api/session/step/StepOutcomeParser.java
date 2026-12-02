package com.ekyc.api.session.step;

import com.ekyc.api.session.SessionExceptions;
import java.util.Map;
import org.springframework.stereotype.Component;

/**
 * Turns a step attempt's request body into a {@link StepEngine.StepOutcome}.
 *
 * <p><strong>THE PROVIDER AND MODEL VERSION ARE NOT OPTIONAL, AND THAT IS THE POINT OF
 * THE PLATFORM'S SANDBOX PROMISE.</strong> The platform's claim is that an OSS result can
 * never be mistaken for a real one. A result row with no provider on it cannot be told
 * apart from a real provider's result, so the provider is written on EVERY result — and
 * for a step that used no provider at all, the provider is the platform's own name.
 *
 * <p>That is why the request body does not carry the provider. The provider is a fact
 * about the execution, not a claim by the caller: a caller that could name its own
 * provider could label an OSS result as a real one, and the label would be believed.
 *
 * <p><strong>THE RESULT PAYLOAD IS ECHOED, NOT INTERPRETED.</strong> This task builds the
 * ENGINE; the individual step handlers (task 8.3's OTP, task 8.7's document capture) come
 * later and will interpret it. So the payload is carried through as JSON and stored
 * verbatim — the engine's job is to record the attempt, not to decide what it meant.
 */
@Component
public class StepOutcomeParser {

    /**
     * The provider name recorded for a step that used no external provider.
     *
     * <p><strong>"PLATFORM" IS A PROVIDER NAME ON PURPOSE.</strong> The column says which
     * provider produced this result, and the platform IS the producer for a step that
     * needs no external service. Leaving it NULL would make "no provider was involved" and
     * "nobody recorded the provider" indistinguishable — and the second of those is a bug
     * worth being able to see.
     */
    public static final String PLATFORM_PROVIDER = "PLATFORM";

    /**
     * The model version recorded for a step that used no external provider.
     */
    public static final String PLATFORM_MODEL_VERSION = "platform-1";

    /**
     * The request body's key naming the outcome.
     */
    private static final String STATUS_KEY = "status";

    /**
     * The request body's key naming the result payload.
     */
    private static final String RESULT_KEY = "result";

    /**
     * The request body's key naming the reason code.
     */
    private static final String REASON_CODE_KEY = "reasonCode";

    /**
     * The request body's key naming the reason detail.
     */
    private static final String REASON_DETAIL_KEY = "reasonDetail";

    /**
     * Parses the request body.
     *
     * @param request the body, possibly null
     * @return the outcome
     */
    public StepEngine.StepOutcome parse(Map<String, Object> request) {
        if (request == null || request.isEmpty()) {
            // An empty body is a successful attempt at a step that needs no input — the
            // step handler will decide whether that is enough. The engine records it.
            return new StepEngine.StepOutcome(
                    StepStatus.SUCCESS, "{}", PLATFORM_PROVIDER, PLATFORM_MODEL_VERSION,
                    null, null);
        }

        StepStatus status = parseStatus(request.get(STATUS_KEY));
        String resultJson = toJson(request.get(RESULT_KEY));
        String reasonCode = asString(request.get(REASON_CODE_KEY));
        String reasonDetail = asString(request.get(REASON_DETAIL_KEY));

        return new StepEngine.StepOutcome(
                status, resultJson, PLATFORM_PROVIDER, PLATFORM_MODEL_VERSION,
                reasonCode, reasonDetail);
    }

    /**
     * Parses the outcome's status.
     *
     * <p><strong>AN ABSENT STATUS MEANS SUCCESS.</strong> The request body is the
     * CUSTOMER's — the customer's step succeeded, and the platform is told what happened.
     * A caller that wanted a failure recorded would be the platform's own step handler,
     * which calls the engine directly rather than through this parser.
     */
    private StepStatus parseStatus(Object value) {
        if (value == null) {
            return StepStatus.SUCCESS;
        }
        String text = String.valueOf(value);
        try {
            return StepStatus.valueOf(text);
        } catch (IllegalArgumentException exception) {
            throw new SessionExceptions.Unprocessable(
                    "session.invalid_step_status",
                    "There is no step status of type " + text + ".",
                    Map.of("status", text));
        }
    }

    /**
     * Serialises the result payload.
     */
    private String toJson(Object value) {
        if (value == null) {
            return "{}";
        }
        if (value instanceof String text) {
            // A string is already JSON if it parses as JSON, and a bare string if it does
            // not. Either way it must end up as a jsonb document, not as a quoted string.
            String trimmed = text.trim();
            if (trimmed.startsWith("{") || trimmed.startsWith("[")) {
                return trimmed;
            }
            return "{\"value\":\"" + escape(text) + "\"}";
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper()
                    .writeValueAsString(value);
        } catch (com.fasterxml.jackson.core.JsonProcessingException exception) {
            throw new SessionExceptions.Unprocessable(
                    "session.invalid_step_result",
                    "The step result could not be read as JSON.",
                    Map.of());
        }
    }

    /**
     * Escapes a string for embedding in a JSON object.
     */
    private String escape(String text) {
        return text.replace("\\", "\\\\")
                .replace("\"", "\\\"")
                .replace("\n", "\\n")
                .replace("\r", "\\r")
                .replace("\t", "\\t");
    }

    /**
     * Reads a value as a string, or null.
     */
    private String asString(Object value) {
        if (value == null) {
            return null;
        }
        String text = String.valueOf(value);
        return text.isBlank() ? null : text;
    }
}
