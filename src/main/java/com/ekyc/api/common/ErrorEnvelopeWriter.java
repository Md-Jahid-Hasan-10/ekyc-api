package com.ekyc.api.common;

/**
 * Writes the platform's error envelope from inside a servlet filter.
 *
 * <p><strong>WHY THIS CLASS EXISTS, AND WHY IT WAS FOUND BY RUNNING THE CODE.</strong>
 *
 * <p>Five filters in this codebase write an error response by hand, because a filter runs
 * BEFORE Spring MVC's exception handling and so cannot throw an exception that the
 * {@code @RestControllerAdvice} would turn into a response. Each one built its body with a
 * string template.
 *
 * <p><strong>AND EVERY ONE OF THEM PRODUCED MALFORMED JSON.</strong> The template was:
 *
 * <pre>
 *   {"data":null,"error":{"code":"%s","message":"%s","details":{}},"requestId":%s}
 * </pre>
 *
 * <p>The correlation id is a UUID, and a bare UUID is <strong>not</strong> a JSON value —
 * a JSON string has to be quoted. So the body came out as:
 *
 * <pre>
 *   {"data":null,"error":{...},"requestId":b62d92c5-6c1f-...}
 * </pre>
 *
 * <p>which no JSON parser will read. Jackson rejects it with "Unrecognized token
 * 'b62d92c5': was expecting (JSON String, Number, Array, Object or token 'null', 'true' or
 * 'false')".
 *
 * <p><strong>WHY THAT IS WORSE THAN IT LOOKS.</strong> A malformed error envelope is
 * worse than no envelope at all. The client cannot read the error code, so it cannot tell
 * the user what went wrong — and for the forced-password-change response, that means the
 * user is not told to change their password, which is the entire purpose of the response.
 * The status code still says 403, so a client that only looks at the status is fine; but
 * every client that parses the body gets a parse error, and the parse error is what the
 * user sees.
 *
 * <p>And it was invisible in review, because the template LOOKED right. It is only wrong
 * for one class of value — a UUID — and a UUID looks like a plausible JSON value to a human
 * reading the template.
 *
 * <p><strong>WHY A HELPER RATHER THAN FOUR FIXES.</strong> Four copies of the same
 * template is four chances to have the same bug, and the bug is invisible in all four.
 * This helper makes the correct form the only form: the correlation id is quoted here, and
 * a caller cannot get it wrong by accident.
 *
 * <p><strong>WHY THE ESCAPING IS DONE HERE AND NOT BY THE CALLER.</strong> The code and
 * the message are caller-supplied and are inserted into a JSON string literal, so they
 * have to be escaped. A message containing a quote character would otherwise break the
 * envelope the same way the correlation id did. Escaping belongs with the format that
 * needs it.
 */
public final class ErrorEnvelopeWriter {

    private ErrorEnvelopeWriter() {
        // Not instantiable. This class is a namespace.
    }

    /**
     * The error envelope, as a JSON string.
     *
     * @param code    the stable machine-readable error code
     * @param message the human-readable message
     * @return the JSON body
     */
    public static String errorBody(String code, String message) {
        return errorBody(code, message, "");
    }

    /**
     * The error envelope, as a JSON string, with a {@code details} node.
     *
     * <p>The details node is inserted RAW, so the caller is responsible for it being
     * valid JSON. That is a deliberate choice: the details are structured, and a caller
     * that has a JSON object should not have to escape it into a string to have it land
     * as an object.
     *
     * @param code    the stable machine-readable error code
     * @param message the human-readable message
     * @param details the raw JSON for the {@code details} node, or an empty string for
     *                {@code {}}
     * @return the JSON body
     */
    public static String errorBody(String code, String message, String details) {
        String safeDetails = details == null || details.isBlank() ? "{}" : details;
        return """
                {"data":null,"error":{"code":"%s","message":"%s","details":%s},\
                "requestId":"%s"}
                """.formatted(escape(code), escape(message), safeDetails,
                escape(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * The error envelope, as a JSON string, with a numeric detail.
     *
     * @param code              the stable machine-readable error code
     * @param message           the human-readable message
     * @param detailName        the detail's name
     * @param detailValue       the detail's value
     * @return the JSON body
     */
    public static String errorBodyWithNumber(String code, String message, String detailName,
            long detailValue) {
        return """
                {"data":null,"error":{"code":"%s","message":"%s",\
                "details":{"%s":%d}},"requestId":"%s"}
                """.formatted(escape(code), escape(message), escape(detailName), detailValue,
                escape(CorrelationIdHolder.getOrCreate()));
    }

    /**
     * Escapes a string for use as a JSON string literal.
     *
     * <p>Enough for the values that go in here: a code, a message, and a correlation id.
     * The control characters are escaped too, because a message carrying a newline would
     * otherwise produce a body that a strict parser rejects — the same class of defect as
     * the unquoted correlation id, one level down.
     *
     * @param value the value
     * @return the escaped value, without the surrounding quotes
     */
    private static String escape(String value) {
        if (value == null) {
            return "";
        }
        StringBuilder escaped = new StringBuilder(value.length() + 8);
        for (int index = 0; index < value.length(); index++) {
            char character = value.charAt(index);
            switch (character) {
                case '"' -> escaped.append("\\\"");
                case '\\' -> escaped.append("\\\\");
                case '\n' -> escaped.append("\\n");
                case '\r' -> escaped.append("\\r");
                case '\t' -> escaped.append("\\t");
                case '\b' -> escaped.append("\\b");
                case '\f' -> escaped.append("\\f");
                default -> {
                    if (character < 0x20) {
                        escaped.append(String.format("\\u%04x", (int) character));
                    } else {
                        escaped.append(character);
                    }
                }
            }
        }
        return escaped.toString();
    }
}
