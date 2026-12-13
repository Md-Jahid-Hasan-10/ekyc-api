package com.ekyc.api.risk;

import jakarta.validation.Valid;
import jakarta.validation.constraints.DecimalMax;
import jakarta.validation.constraints.DecimalMin;
import jakarta.validation.constraints.Min;
import jakarta.validation.constraints.NotBlank;
import jakarta.validation.constraints.NotEmpty;
import jakarta.validation.constraints.NotNull;
import java.util.List;

/**
 * WHAT A TENANT ADMINISTRATOR SENDS WHEN THEY SAVE THEIR RISK MATRIX.
 *
 * <p><strong>THE REQUEST NAMES NO TENANT.</strong> The tenant comes from the JWT's claim.
 * A body that could name a tenant would let a caller change another bank's rules, and the
 * audit trail would attribute the change to a bank that never made it.
 *
 * <p><strong>THE NUMBERS ARE CHECKED BY THE ANNOTATIONS AND THEN AGAIN BY THE
 * SERVICE.</strong> The annotations catch a malformed body at the edge of the request; the
 * service checks the things annotations cannot — that the weights add up, that the bands
 * do not overlap, and that every factor has its "not collected" answer.
 */
public record RiskMatrixRequest(

        @NotEmpty(message = "A risk matrix must have at least one factor.")
        @Valid
        List<FactorRequest> factors,

        @NotEmpty(message = "A risk matrix must have at least one band.")
        @Valid
        List<ThresholdRequest> thresholds) {

    /**
     * ONE FACTOR — a question, how much it counts, and its answers.
     *
     * @param code          the factor's code
     * @param label         the factor's label
     * @param weight        how much the factor counts, 0..1
     * @param missingPoints what an unanswered factor is worth, 0..100
     * @param values        the answers it accepts
     */
    public record FactorRequest(
            @NotBlank(message = "A factor must have a code.")
            String code,

            @NotBlank(message = "A factor must have a label.")
            String label,

            @NotNull(message = "A factor must have a weight.")
            @DecimalMin(value = "0.0", message = "A weight cannot be below 0.")
            @DecimalMax(value = "1.0", message = "A weight cannot be above 1.")
            Double weight,

            @NotNull(message = "A factor must say what an unanswered factor is worth.")
            @DecimalMin(value = "0.0", message = "Missing points cannot be below 0.")
            @DecimalMax(value = "100.0", message = "Missing points cannot be above 100.")
            Double missingPoints,

            @NotEmpty(message = "A factor must have at least one answer.")
            @Valid
            List<ValueRequest> values) {

        /**
         * The weight, as a primitive.
         *
         * <p><strong>NAMED DIFFERENTLY FROM THE COMPONENT ON PURPOSE.</strong> A record's
         * accessor may not change the component's type, so a {@code double weight()} would
         * not compile. The service reads this one, and the annotation layer has already
         * rejected a null.
         *
         * @return the weight
         */
        public double weightAsDouble() {
            return weight == null ? 0.0 : weight;
        }

        /**
         * The missing points, as a primitive.
         *
         * @return the missing points
         */
        public double missingPointsAsDouble() {
            return missingPoints == null ? 0.0 : missingPoints;
        }
    }

    /**
     * ONE ANSWER — what a customer can say, and what it is worth.
     *
     * <p><strong>THE POSITION AND THE ACTIVE FLAG ARE OPTIONAL IN THE BODY, AND BOTH
     * HAVE A MEANINGFUL DEFAULT.</strong> A console that has not been touched yet sends no
     * position, and the service numbers the answers in the order it received them — which
     * is the order the console was showing. A console that sends no active flag is
     * describing answers that are still offered, because that is what an answer is until
     * somebody deactivates it.
     *
     * @param code     the answer's code
     * @param label    the answer's label
     * @param points   what the answer is worth, 0..100
     * @param position where the answer sits in the list; null means "the order I sent"
     * @param active   whether the answer is still offered; null means yes
     */
    public record ValueRequest(
            @NotBlank(message = "An answer must have a code.")
            String code,

            @NotBlank(message = "An answer must have a label.")
            String label,

            @NotNull(message = "An answer must have a value.")
            @DecimalMin(value = "0.0", message = "Points cannot be below 0.")
            @DecimalMax(value = "100.0", message = "Points cannot be above 100.")
            Double points,

            @Min(value = 0, message = "An answer's position cannot be below 0.")
            Integer position,

            Boolean active) {

        /**
         * The points, as a primitive.
         *
         * @return the points
         */
        public double pointsAsDouble() {
            return points == null ? 0.0 : points;
        }

        /**
         * Whether the answer is still offered.
         *
         * @return true unless the body said otherwise
         */
        public boolean activeOrDefault() {
            return active == null || active;
        }

        /**
         * Creates an answer that is offered, and sits at the end of its factor's list.
         *
         * <p><strong>THE SHORTER FORM IS FOR A CONSOLE THAT HAS NOT BEEN TOUCHED YET.</strong>
         * A body that names only the code, the label and the points is a complete
         * description of an answer: it is offered, and it is at the end of the list.
         *
         * @param code   the answer's code
         * @param label  the answer's label
         * @param points what the answer is worth, 0..100
         */
        public ValueRequest(String code, String label, Double points) {
            this(code, label, points, null, null);
        }
    }

    /**
     * ONE BAND — the lowest score in it, and the grade it awards.
     *
     * @param band         the band's name
     * @param grade        the grade the band awards
     * @param minimumScore the lowest score in the band
     */
    public record ThresholdRequest(
            @NotBlank(message = "A band must have a name.")
            String band,

            @NotBlank(message = "A band must award a grade.")
            String grade,

            @NotNull(message = "A band must have a floor.")
            @DecimalMin(value = "0.0", message = "A band cannot start below 0.")
            @DecimalMax(value = "100.0", message = "A band cannot start above 100.")
            Double minimumScore) {

        /**
         * The floor, as a primitive.
         *
         * @return the floor
         */
        public double minimumScoreAsDouble() {
            return minimumScore == null ? 0.0 : minimumScore;
        }
    }
}
