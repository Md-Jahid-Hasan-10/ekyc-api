package com.ekyc.api.record;

import java.util.Map;

/**
 * The merged-records module's refusals.
 *
 * <p><strong>A REFUSAL IS A MESSAGE, NOT A STACK TRACE.</strong> Every one of these is a
 * situation a bank can act on, and the message says what to do about it. A bank that asks
 * for a filter the platform does not know gets told which values it can use.
 */
public final class RecordExceptions {

    // Not instantiable. This class is a namespace.
    private RecordExceptions() {
    }

    /**
     * The base of the module's refusals.
     */
    public abstract static class RecordException extends RuntimeException {

        private static final long serialVersionUID = 1L;

        /**
         * @param message the message
         */
        protected RecordException(String message) {
            super(message);
        }
    }

    /**
     * A record that this tenant cannot see.
     *
     * <p><strong>A RECORD THAT IS NOT THIS TENANT'S IS A RECORD THAT DOES NOT EXIST.</strong>
     * The row-level security policy already makes it invisible, so the service cannot see
     * it; and the refusal says so in one message, so a caller who reaches a record by
     * another route learns nothing from the difference.
     */
    public static class RecordNotFound extends RecordException {

        private static final long serialVersionUID = 1L;

        public static final String MESSAGE =
                "No such KYC record.";

        public RecordNotFound() {
            super(MESSAGE);
        }
    }

    /**
     * A request that breaks a rule the platform enforces.
     *
     * <p><strong>AN UNKNOWN FILTER VALUE IS A 422, NOT AN EMPTY LIST.</strong> A bank that
     * filters by a status the platform does not know would otherwise get zero records and
     * read that as "we have no cases in that state" — when the truth is "you spelled it
     * wrong". A refusal names the values that would have worked.
     */
    public static class Unprocessable extends RecordException {

        private static final long serialVersionUID = 1L;

        private final String code;

        private final Map<String, Object> details;

        public Unprocessable(String code, String message, Map<String, Object> details) {
            super(message);
            this.code = code;
            this.details = details == null ? Map.of() : Map.copyOf(details);
        }

        /**
         * The machine-readable code.
         *
         * @return the code
         */
        public String getCode() {
            return code;
        }

        /**
         * The details.
         *
         * @return the details
         */
        public Map<String, Object> getDetails() {
            return details;
        }
    }
}
